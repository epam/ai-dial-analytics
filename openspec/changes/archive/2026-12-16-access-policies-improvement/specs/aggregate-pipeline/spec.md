## RENAMED Requirements

- FROM: `### Requirement: A rollup target's clearance is its own`
- TO: `### Requirement: A rollup target's column access is its own`

## MODIFIED Requirements

### Requirement: Aggregate spec vocabulary

An `aggregate` pipeline's `spec` SHALL declare `measures` over its input, plus an optional `filter`
and an optional `trigger.group_by` (the **form declaration**), unless it declares `sql` instead (the
**SQL declaration**, see **An aggregate pipeline may be declared as one SQL statement**). The two are
mutually exclusive. `measures` SHALL be required for the form declaration only, and an SQL declaration
SHALL carry no `measures`, no `filter` and no `trigger.group_by`. The form declaration SHALL be
engine-agnostic: it names no ClickHouse function and no engine construct. The rules below describe the
form declaration's members; an SQL declaration is held to the same outcomes by the SQL requirements
named there.

**`trigger.group_by`** SHALL be an ordered list of key parts, each either:

- a plain **field of the input entity** — a declared column of the input source, or an exposed column
  of one of its ACTIVE enrichments addressed by its qualified flat name — or
- a **time bucket** `{trunc: {col, unit}, as: <name>}` over a declared `date`/`timestamp` column, with
  `unit` from the closed set `{hour, day, week, month}` (week starting Monday/ISO; month starting at
  midnight on the 1st). The bucketed column SHALL likewise be any `date`/`timestamp` field of the
  input entity.

**`trigger.group_by` MAY be omitted**, in which case it SHALL be **derived from the target's
`ordering_key`**: one plain key part per key column, in the target's own key order, admitted only
when **every** `ordering_key` column is an input column of the same name. A declaration whose target
`ordering_key` names a column the input does not carry under that name — a namespaced enrichment
column reached through an alias, say — SHALL be rejected with HTTP 422 asking for the explicit form,
**at the declaration gate** (see [pipeline-registry](../pipeline-registry/spec.md)) rather than at
the moment the declaration is stored: an aggregate pipeline is always registered disabled, so a
registration arms nothing and the refusal lands when the pipeline is armed, previewed,
or executed. The grain is the same fact on both objects, and the equality check below has nothing to
disagree with when only one of them states it.

An SQL declaration SHALL NOT have its group key derived: its keys are the statement's own `GROUP BY`,
and derivation SHALL leave `trigger.group_by` empty for it rather than fill it from the `ordering_key`.

A derived `trigger.group_by` SHALL be **expanded into the stored spec** by the derivation half of the
gate, which runs on **every** declaration write, rather than being re-derived behind every consumer.
The derivation source cannot move — an `ordering_key` column can neither be dropped nor renamed — so
the expansion is stable across writes, it keeps the target-binding equality check meaningful for a
declaration that *did* state its keys, and it makes the echo below automatic. The visible consequence
is that the authored projection shows the expanded key, because that is what was stored.

Derivation SHALL be **best-effort and non-destructive**: where it cannot run — a write that leaves the
declaration with no resolvable input entity, or a target whose `ordering_key` does not derive — the
stored group key SHALL be left as it was rather than replaced with an empty one. Erasing it would be
worse than never having derived it: the target-binding equality check, the enrichment drop/rename
guard and the column-writer resolution all read the *stored* keys, so a write that silently emptied
them would widen what an unrelated schema change is allowed to do. An empty stored list SHALL be
read as "not declared yet", never as "declared to group by nothing", since no valid aggregate
declaration has zero group keys.

Derivation matches by **name**, and cannot detect a name that means something else: an input column
sharing the ordering key's name but not what the author meant would group the wrong thing silently.
The derived key SHALL therefore be **echoed expanded** on the pipeline read, where an author sees it
before the pipeline is armed. The preview does not echo it, and shows instead the column it resolved
to in its portable `statement` (see "Dry-run preview of an aggregate declaration").

**At most one** time bucket SHALL appear in a `trigger.group_by`. A `unit` outside the supported set SHALL be
rejected with HTTP 422 stating the supported units. The set is narrower than the truncation function the
query catalog offers: a bucket finer than an hour would carry about as many keys as the rows it
summarizes, and a refresh costs per dirty key. Widening it further is additive.

A `month` bucket SHALL be a **calendar** month, not a fixed number of days, and SHALL be compiled through
the catalog's calendar truncation rather than its fixed-width binning. The pruning bound a bucketed
refresh applies SHALL step by one calendar month accordingly, inside the statement, so the step past the
last dirty bucket stays in the same calendar the bucketing used.

A `month` bucket SHALL be bindable to a `date` or a `timestamp` target column: a month start is midnight
on the 1st, so either temporal type holds it without loss.

**`measures`** SHALL be a non-empty list of `{name, fn, column?, where?, distinct?}` entries. `fn` SHALL
come from the aggregate functions of the shared query function catalog (`count`, `sum`, `avg`, `min`,
`max`, `group_uniq_array`), and `column` SHALL be a field of the input entity.

**An omitted `column` SHALL be resolved by `fn`.** For `count` it SHALL keep meaning `count(*)` — a row
count over the group, naming no column. For **every other** function it SHALL default to the measure's
own `name`, which is the common case: the measure is named after the input column it aggregates. The
rule is deliberately function-aware rather than a flat "defaults to `name`": `count` with no column is
a row count that no column name can express, and `count(<column>)` skips NULLs where `count(*)` does
not, so a flat default would silently change what a column-less count counts.

A defaulted `column` cannot detect an input that carries **two** plausibly-named columns, where the
one the author meant is not the one whose name matches the measure — a live shape, not a hypothetical.
The resolved `column` SHALL therefore be **echoed expanded** on the pipeline read, in the same place
and for the same reason as a derived `trigger.group_by`.

A `group_uniq_array` measure SHALL bind only to an `array` target column — it collects the
group's distinct non-null values as a set, sorted so that a recompute of unchanged rows writes the
identical value and the target's collapse stays a no-op — and that column's declared `element_type`
SHALL equal its input column's declared type, whose values the set holds unconverted (see "An array
measure's element type must match its input"). A measure SHALL be **one
function over one column**: no expression is permitted inside a measure. Per-row arithmetic SHALL be a
derived column on the input, and ratios or other expressions *over* measures SHALL be computed at query
time over the stored additive measures — never stored, because a ratio cannot be re-aggregated across
buckets.

The SQL declaration is the deliberate exception: its measures are select expressions, so per-row
arithmetic inside an aggregate (`sum(a * b)`) and an expression over aggregates (`sum(x) / count(*)`) are
admitted within the rules of **An SQL declaration's expressions are deterministic and typed as the form
path's are**. A stored ratio is correct per group, because each dirty group is recomputed in full, but it
still cannot be re-aggregated across groups. Storing one is the author's choice.

A catalog aggregate requiring **more than one argument** SHALL be rejected with HTTP 422 naming the function
and its signature: a measure carries exactly one input column and cannot express such a call. No aggregate
currently in the catalog takes two, so this is a guard on future additions rather than a live restriction —
but it has to be enforced at declaration, because unrejected the declaration would validate, store and
enable, and the arity failure would then be raised inside every scheduled refresh, recorded only in
`state.last_error`. The pipeline SHALL be keyed on the catalog descriptor's required-argument count rather than
on a list of function names, so an addition is covered without a change here.

The arity rule SHALL apply to the form declaration's `measures` only. An SQL declaration calls a catalog
aggregate with the arguments its own signature takes, so a two-argument aggregate such as `arg_max` is
admitted there as a measure, subject to the SQL type rules.

**`measures[].distinct`**, when `true`, SHALL deduplicate the values of the measure's input column before
the function is applied, so the measure counts or aggregates the group's *distinct* values rather than its
rows. It SHALL default to `false`, and a declaration that omits it SHALL compile exactly as it does
without the field — the quantifier is additive and changes no stored declaration's meaning. A measure
whose `distinct` is `false` SHALL NOT echo it: a response that repeats a default carries no
information, and on the live registry it is the single most repeated member of the whole declaration.
An omitted `distinct` on the wire SHALL continue to bind as `false`.

`distinct` SHALL be accepted only for a function the shared catalog marks `distinct_supported`, and
rejected with HTTP 422 otherwise, naming the function. The acceptability SHALL be read from the catalog
descriptor rather than from a list of function names here, so the pipeline surface and the query surface
cannot disagree about the same function: the query DSL and the SQL front end already accept the quantifier
for `count`, `sum` and `avg` and already refuse it for `group_uniq_array`, whose result is the group's
distinct values already. A rejection for `group_uniq_array` SHALL say so rather than report a generic
unsupported-flag error, matching what the query surface answers.

`distinct: true` SHALL require a `column`. A `count` with no column is a row count, and there is no value
to deduplicate — accepting the pair would store a declaration whose only honest rendering is the
non-distinct one.

`distinct` SHALL compose with `where`: the predicate chooses which of the group's rows the measure reads,
and `distinct` deduplicates the values on those rows. The two are independent, and neither weakens the
one-function-over-one-column rule — `distinct` is a quantifier on the operand, not an expression over it.

`distinct` SHALL introduce no new nullability consequence, and "A nullable measure result requires a
nullable target column" SHALL apply to a distinct measure unchanged: a distinct `count` of nothing is `0`
exactly as a plain `count` of nothing is, and a distinct `sum`/`avg` over a group holding no non-null
value is NULL for the reason the pipeline already gives — its input column is nullable. The quantifier
deduplicates values that are already there; it cannot make a result NULL that would otherwise not be.

**`measures[].where`**, when present, SHALL be a predicate in the same bounded SQL-boolean grammar as
`filter`, over declared and entitled fields of the input entity, scoping *that measure* to a subset of its
group's rows. It SHALL be validated at declaration, and its referenced columns SHALL run the same
read-column entitlement check `filter`'s do — a predicate reads its columns even though it derives
nothing from them, and without the check a measure predicate would be a way to test a protected value one
comparison at a time. It SHALL NOT narrow the rows the declaration's other measures read, and SHALL NOT
narrow the dirty-key set a refresh recomputes: a key whose only matching rows fall outside the window must
still be recomputed in full.

A `where` does **not** relax the one-function-over-one-column rule above. It is a row-*membership*
predicate — it chooses which of the group's rows the function reads, and the function still reads one
column of each. That distinction is what makes it additive rather than a loophole: the declarations it
enables have no other expressible form, because `filter` is one predicate over the whole declaration and
narrowing it narrows every measure with it. A whole-chain cost that must sum only the rows starting a
chain is the motivating case.

**A row-membership predicate is not a substitute for `distinct`**, and the two SHALL NOT be conflated: a
`where` selects rows by a property each row carries on its own, so it cannot express "one row per distinct
value of a column" — which row of a group is the representative is a property of the group, not of the
row. Counting the entities in a group whose grain is coarser than its input's row grain is therefore a
`distinct` count and nothing else. Attempting it with a predicate is not merely imprecise but can select
no row at all, silently reporting `0` for a group that holds many entities, when the rows the predicate
would have matched are rows the declaration's `filter` necessarily excludes.

**`filter`**, when present, SHALL be a predicate in the same bounded SQL-boolean grammar the query
façade and enrich declarations use, over declared and entitled fields of the input entity. It is optional in
general and **required** when a `trigger.group_by` key reads a nullable column — see "A nullable group key requires
a declared filter".

**`freshness`** SHALL NO LONGER be accepted on the wire, and SHALL NO LONGER be echoed on a read. It
declared one legal value through three levels of nesting and carried no information: `periodic` is the
only implemented mode, and every other value was already refused. It SHALL be refused at the binding
with HTTP 400 `bad_request` naming the field, on registration and on patch alike.

A stored spec carrying no `freshness` SHALL read back as `periodic`, so no stored declaration changes
meaning and no re-arm can start failing; the guard rejecting any other mode SHALL be kept, as the
check on a hand-edited stored row. An **explicitly null** stored `freshness` SHALL also validate: an
explicit null is honoured where an absent member falls back to the default, so the mapper SHALL leave
the member untouched rather than writing a null through it.

**`trigger`** SHALL be `{kind: "schedule", cron: <expression>}`. Any other trigger kind SHALL be
rejected with HTTP 422.

#### Scenario: A measure carrying an expression is rejected

- **WHEN** a `measures` entry supplies an expression instead of a single column
- **THEN** the request is rejected with HTTP 422 pointing at derived columns and query-time expressions

#### Scenario: A measure naming a multi-argument aggregate is rejected

- **WHEN** a `measures` entry names a catalog aggregate whose signature takes two required arguments
- **THEN** the request is rejected with HTTP 422 naming the function, its argument count and its signature,
  and stating that a measure carries exactly one input column

#### Scenario: A distinct count counts entities, not rows

- **GIVEN** an input whose rows are one hop and a group holding 1,200 hops across 40 distinct
  `trace_id` values
- **WHEN** a measure declares `fn: "count"`, `column: "trace_id"` and `distinct: true`
- **THEN** the measure writes `40`

#### Scenario: A distinct quantifier is accepted for a function the catalog marks distinct_supported

- **WHEN** a measure declares `distinct: true` with `fn` of `count`, `sum` or `avg` and a `column`
- **THEN** the declaration is accepted

#### Scenario: A distinct quantifier on a function that does not support it is rejected

- **WHEN** a measure declares `distinct: true` with `fn` of `min` or `max`
- **THEN** the request is rejected with HTTP 422 naming the function, and the decision is taken from the
  catalog descriptor's `distinct_supported` rather than from a list of names in this capability

#### Scenario: A distinct quantifier on an array measure is rejected as redundant

- **WHEN** a measure declares `fn: "group_uniq_array"` with `distinct: true`
- **THEN** the request is rejected with HTTP 422 stating that the function already returns the group's
  distinct values, the same answer the query surface gives for the equivalent `DISTINCT`

#### Scenario: A distinct count with no column is rejected

- **WHEN** a measure declares `fn: "count"` and `distinct: true` but omits `column`
- **THEN** the request is rejected with HTTP 422 stating that a distinct count needs a column to
  deduplicate

#### Scenario: A distinct measure composes with its own predicate

- **GIVEN** a measure declaring `fn: "count"`, `column: "trace_id"`, `distinct: true` and
  `where: "success = true"`
- **WHEN** a refresh compiles the statement
- **THEN** the measure counts the distinct `trace_id` values of the group's rows satisfying the predicate,
  and a group whose rows all fail it writes `0`

#### Scenario: An omitted distinct quantifier changes nothing

- **GIVEN** a pipeline declared before this capability accepted `distinct`
- **WHEN** a refresh compiles its statement
- **THEN** every measure renders exactly as it did before, since an absent `distinct` is `false`

#### Scenario: A measure predicate scopes only its own measure

- **GIVEN** a declaration whose `chain_price` measure declares `where: "parent_deployment IS NULL"` and
  whose `total_tokens` measure declares none
- **WHEN** a refresh compiles the statement
- **THEN** `chain_price` aggregates only the group's rows satisfying the predicate, `total_tokens` aggregates
  every row of the group, and the predicate appears in neither half's `WHERE` clause

#### Scenario: A malformed measure predicate is rejected at declaration

- **WHEN** a `measures[].where` fails the bounded SQL-boolean grammar, or names a field the input entity
  does not publish
- **THEN** the request is rejected with HTTP 422, rather than stored and left to fail inside every refresh

#### Scenario: A measure predicate over a sensitive column the caller may not read is refused

- **WHEN** a `measures[].where` references a sensitive input column the calling identity's effective read-column
  policy hides, as a `non_sensitive` selector does
- **THEN** the request is refused with HTTP 403 `column_not_entitled`, the same as for a `filter` over that column

#### Scenario: An unsupported bucket unit is rejected

- **WHEN** a `trigger.group_by` time bucket declares a `unit` outside `{hour, day, week, month}`
- **THEN** the request is rejected with HTTP 422 stating the supported units

#### Scenario: A month bucket produces calendar months

- **WHEN** a pipeline groups by a `month` time bucket over a timestamp column
- **THEN** each bucket starts at UTC midnight on the first of its month, months of differing lengths each
  form exactly one bucket, and the refresh's pruning bound steps by one calendar month

#### Scenario: A month bucket bound to a date target column is accepted

- **WHEN** a `month` bucket's `as` name is bound to a target column declared `date`
- **THEN** the declaration is accepted, since a month start carries no time-of-day to lose

#### Scenario: Two time buckets are rejected

- **WHEN** a `trigger.group_by` declares two `trunc` parts
- **THEN** the request is rejected with HTTP 422

#### Scenario: A declared freshness is refused by name

- **WHEN** a registration or patch carries `freshness`, whatever its `mode`
- **THEN** the request is rejected with HTTP 400 `bad_request` naming the field, and nothing is stored

#### Scenario: A stored spec with no freshness still validates

- **WHEN** a stored aggregate spec carrying no `freshness` member is re-validated on a patch or an
  enable
- **THEN** it reads back as `periodic` and the validation passes

#### Scenario: A stored spec with an explicit null freshness still validates

- **WHEN** a stored aggregate spec carries `"freshness": null` explicitly
- **THEN** re-validation passes, rather than reporting that a mode is required

#### Scenario: A read no longer echoes freshness

- **WHEN** `GET /v1/pipelines/{name}` is called for an `aggregate` pipeline in either projection
- **THEN** the response carries no `freshness` member

#### Scenario: group_by is derived from the target's ordering key

- **WHEN** `POST /v1/pipelines` registers an `aggregate` pipeline with no `trigger.group_by`, whose
  target's `ordering_key` is a single column the input carries under the same name
- **THEN** the pipeline is accepted, the stored spec carries that column as its one plain group key,
  and the compiled projection echoes it expanded

#### Scenario: A group_by that cannot be derived is refused at the declaration gate

- **GIVEN** an `aggregate` pipeline registered with no `trigger.group_by`, whose target's
  `ordering_key` names a column the input carries only as a namespaced enrichment column
- **WHEN** the registration is stored
- **THEN** it is accepted with no group key derived, because an aggregate registers disabled and
  arms nothing
- **AND WHEN** the pipeline is armed, or previewed
- **THEN** the request is rejected with HTTP 422 asking for the explicit `trigger.group_by` form

#### Scenario: A write that cannot re-derive leaves the stored group key untouched

- **GIVEN** a disabled `aggregate` pipeline whose `trigger.group_by` was derived from its target's
  `ordering_key`
- **WHEN** a declaration patch leaves the declaration with no resolvable input entity, so the key
  cannot be re-derived
- **THEN** the stored group key is left as it was rather than stored empty, and the target-binding
  and drop/rename guards that read it keep seeing what the pipeline will group by

#### Scenario: A patch may omit a group_by the registration omitted

- **WHEN** `PATCH /v1/pipelines/{name}` supplies a complete declaration with no `trigger.group_by` for
  a pipeline registered without one
- **THEN** the patch is accepted, rather than demanding a field the registration said was optional

#### Scenario: A column-less count compiles to a row count

- **WHEN** a measure declares `{"name": "hop_count", "fn": "count"}` with no `column`
- **THEN** it compiles to a row count over the group, not to a count of a column named `hop_count`,
  and the registration is accepted

#### Scenario: A column-less non-count measure defaults to its own name

- **WHEN** a measure declares `{"name": "prompt_tokens", "fn": "sum"}` with no `column`, and the input
  carries a `prompt_tokens` column
- **THEN** it compiles as a sum over that column, and the compiled projection echoes
  `column: "prompt_tokens"` so the resolution is visible

#### Scenario: A defaulted column that is not the one meant is visible before arming

- **WHEN** a measure declares `{"name": "total_price", "fn": "sum"}` on an input carrying both
  `total_price` and `deployment_price`
- **THEN** the declaration is accepted as a sum over `total_price`, and the pipeline read echoes that
  resolved column, while the preview's `statement` shows the sum over it

#### Scenario: An unknown aggregate function is rejected

- **WHEN** a measure names a function outside the catalog's aggregate group
- **THEN** the request is rejected with HTTP 422

#### Scenario: A group key naming an enrichment column is accepted

- **WHEN** a `trigger.group_by` key names an ACTIVE enrichment's exposed column by its qualified flat name, and
  the pipeline declares a `filter`
- **THEN** the declaration is accepted, `inputs` still naming the source the enrichment hangs off

#### Scenario: An unknown qualified name names the enrichment it was resolved against

- **WHEN** a declaration references `"<enrichment>.<column>"` where the enrichment exists but publishes no
  such column
- **THEN** the request is rejected with HTTP 422 naming the enrichment as well as the column, so a typo in
  either half is diagnosable

#### Scenario: An SQL declaration needs no measures

- **WHEN** `POST /v1/pipelines` registers an `aggregate` pipeline carrying `sql` and no `measures`
- **THEN** the declaration is not refused for the missing `measures`, and the stored spec carries none

#### Scenario: An SQL declaration's group key is not derived

- **WHEN** an SQL-declared pipeline is written, armed or read
- **THEN** its stored `trigger.group_by` stays empty, the read echoes no derived key, and the keys are the
  ones the statement's `GROUP BY` names

#### Scenario: An SQL declaration may store a ratio of aggregates

- **WHEN** an SQL declaration writes `sum(total_tokens) / count(*)` to a nullable `decimal` target column
- **THEN** the declaration is accepted, unlike a form measure carrying an expression

#### Scenario: A ratio whose denominator is zero for one group writes NULL for that group

- **WHEN** an armed SQL declaration writes `count(*) / sum(total_tokens)` to a nullable `decimal` target
  column, and one group's `sum(total_tokens)` is `0`
- **THEN** the refresh succeeds, writes NULL for that group and the ratio for every other group, and does
  not fail converting the division's result into the column's `Decimal` type

### Requirement: Sensitive-column governance on the aggregate path

The system SHALL apply the per-column rule to every input column a pipeline references — in
`filter`, `group_by`, and `measures` — at the **declaration gate** and again at execution, against the
acting identity. A pipeline referencing an input column the acting identity's effective read-column policy
hides SHALL be refused with HTTP 403 `column_not_entitled`: a `sensitive` column for an identity reading the
input under a `non_sensitive` selector, and any column an explicit list omits. There is no separate
sensitivity clearance and no other 403 code for this refusal. The rule SHALL follow the grain join: a
`sensitive` column of an ACTIVE
enrichment reached through the input source SHALL be governed exactly as a `sensitive` column of the
source itself, in both halves of this requirement, judged by the source's read-column policy under the
qualified name `<enrichment>.<column>`.

**The declaration-time half runs when the declaration is armed, previewed, or executed** — not when it
is stored (see [pipeline-registry](../pipeline-registry/spec.md)). An aggregate pipeline is always
registered disabled, so a declaration naming a `sensitive` input column is now **stored** before either
half of this rule has been applied to it, and both halves are applied before anything runs.

**Both halves are observable.** Every surface that runs this gate on the
aggregate path — registration, declaration patch, preview, on-demand refresh — requires `REGISTRY_ADMIN`,
which confers no table privilege and no read-column policy, so an author is judged on each table the
declaration reads by its own effective read-column policy there. An author with no read-governing role on
that table, such as one holding only `REGISTRY_ADMIN`, is judged as a `non_sensitive` reader: its
non-sensitive columns stay available to it, and a declaration reading a `sensitive` one is refused the 403,
as on the enrich path (see
[enrichment-registry](../enrichment-registry/spec.md), "Static governance gate on arming and
execution"). The scheduled refresh runs under the system identity, which reads `all` columns, so the 403
half never refuses it. Storage is safe because a stored declaration produces no row until it runs, and it cannot
run without passing both halves against the catalog as it stands then — not because a sensitive
column's name is already readable, which on the discovery surface it is not.

A target column derived from a `sensitive` input column SHALL itself be declared `sensitive`, or the
declaration SHALL be rejected with HTTP 422. This applies to every group key and every measure regardless
of function: a `sum` over a group of one is that row's value, so exempting the additive functions would
leave the same exposure behind a narrower door.

Extending both halves across the join is a condition of this requirement holding, not an addition to it.
The scheduled refresh's elevation to a `sensitive`-entitled identity is justified by the declaration-time
half being total — see "Scheduled refreshes execute under a system identity", which names this rule as
what closes the exposure the elevation would otherwise create. A sensitive enrichment column that could
be aggregated into a plain target column would make that justification false, and the elevation would
launder protected values by design.

**Retiming the declaration-time half to the gate SHALL NOT weaken that justification, and the reason
SHALL be stated rather than assumed.** "Total" here means total with respect to *execution*, not with
respect to storage: a scheduled refresh runs only for an enabled pipeline, arming is a declaration
write, and the gate runs on every write that arms — so no declaration reaches the elevated identity
without having passed this rule against the catalog as it stood when it was armed, and the refresh
re-applies it against the catalog as it stands now. The half that does the closing is the 422 one, and
it is unconditional: a target column not declared `sensitive` refuses the declaration whatever the
acting caller's entitlement, and it refuses it before anything can run. That is deliberate rather than
incidental — the elevation exists precisely because the entitlement half cannot speak for a system
identity, so the justification was never resting on the 403 half being reachable.

Without these, a rollup would be a laundering path: `min`/`max` over a sensitive column, or a sensitive
column used as a group key, would copy protected values into a target column carrying no `sensitive`
flag, readable by anyone who can read the rollup. The entitlement check alone does not close it, because a
scheduled refresh runs under a system identity (see below) that is entitled.

#### Scenario: A sensitive column aggregated into an unprotected target column is rejected

- **WHEN** a pipeline whose measure or group key reads a `sensitive` input column, and whose target
  column is not declared `sensitive`, is armed, previewed, or refreshed
- **THEN** the request is rejected with HTTP 422, whatever read-column policy admits the column to the acting
  identity, the system identity's `all` included; an identity whose policy hides the column is refused
  HTTP 403 `column_not_entitled` instead, and is refused either way

#### Scenario: A caller who may not see sensitive columns never reaches this gate

- **GIVEN** a caller holding `REGISTRY_ADMIN` and no read-governing role on the input, so that it is judged
  there as a `non_sensitive` reader
- **WHEN** it arms or previews a declaration whose measure, group key or `filter` reads a `sensitive` input
  column
- **THEN** the request is rejected with HTTP 403 `column_not_entitled`, and no sample is read
- **AND WHEN** the declaration reads only non-sensitive input columns
- **THEN** the entitlement half passes, and the remaining rules of the gate decide
- **AND WHEN** a caller holding no `REGISTRY_ADMIN` calls registration, declaration patch, preview or
  on-demand refresh at all, with any declaration
- **THEN** the request is refused with HTTP 403 `forbidden` by method security before the declaration
  gate runs

#### Scenario: Governance is re-applied at execution

- **GIVEN** an enabled pipeline whose declaration passed the gate when it was armed
- **WHEN** an input column it reads is declared `sensitive` afterwards while the target column it feeds
  is not, and a scheduled or on-demand refresh runs
- **THEN** the refresh is refused and records the reason rather than writing derived values from that
  column, because the rule resolves the flag from the catalog at execution and not from the declaration

#### Scenario: A sensitive enrichment column aggregated into an unprotected target column is rejected

- **WHEN** a pipeline whose measure or group key reads a `sensitive` column of an enrichment reached
  through its input source, and whose target column is not declared `sensitive`, is armed, previewed
  while disabled, or refreshed
- **THEN** the request is rejected with HTTP 422 naming both columns, whatever read-column policy admits the
  enrichment column to the acting identity; an identity whose source policy hides `<enrichment>.<column>` is
  refused HTTP 403 `column_not_entitled` instead

### Requirement: Dry-run preview of an aggregate declaration

The system SHALL expose `POST /v1/pipelines/{name}/preview` — the **dry-run gate** for an `aggregate`
declaration. Preview SHALL NOT write to the target and SHALL be permitted on a disabled pipeline, so the
declaration can be checked before it is trusted. It is the reason an `aggregate` pipeline is always
registered disabled (see [pipeline-registry](../pipeline-registry/spec.md), "Register and enable
lifecycle"): the gate only means something if nothing runs before it.

**Preview SHALL run the aggregate declaration gate in full, itself, in either state**, and SHALL NOT
rely on the declaration having been gated when it was stored. Now that a declaration may be stored
before it is finished, "it was checked on the way in" is no longer available as an argument, and preview
is the surface an author uses precisely *because* they do not yet want to arm. Every refusal the arming
path produces — target binding, input resolution, the nullability rules, sensitive-column governance,
determinism, enrichment position — SHALL therefore be producible by preview, with the same status and
the same `error` code, so that "preview passes" and "arming will pass" mean the same thing against the
same catalog.

**Running it on an enabled pipeline as well is what this surface already does, and this change leaves it
alone.** Aggregate preview validates the decoded declaration before it compiles anything and has never
consulted `enabled` to decide whether to, so there is no lighter check on this arm to keep — and
describing one would *remove* shipped behaviour: sensitivity propagation, measure typing, target
binding, determinism and the inactive-input refusal would all leave the one surface an operator reads
when a live rollup is producing numbers they do not believe. That is exactly the case where the catalog
has drifted under a declaration and the drift **is** the answer, so withholding it to protect the sample
would be the wrong trade on this kind. The state-dependent split belongs to `enrich` alone, whose
enabled preview keeps its template-placeholder check because an unbound placeholder on an armed
pipeline is drift the operator did not cause (see
[enrichment-registry](../enrichment-registry/spec.md), "Dry-run preview of an enrich declaration"). On
this arm, disabled means "check my work" and enabled means "check my work and show me a sample".

A preview refusal SHALL be the refusal arming would produce, with its status and code, and SHALL report
one problem at a time, as every other refusal on this surface does:

- an **incomplete** declaration (a member the kind requires has not been declared at all) and a complete
  but defective one are both HTTP 422 `pipeline_validation_failed`;
- a column the caller's effective read-column policy hides — a `sensitive` one under a `non_sensitive`
  selector, or any column an explicit list omits — is HTTP 403 `column_not_entitled`;
- a row-confined caller is refused as the row-policy requirement states (HTTP 403);
- a sample over its budget is HTTP 422 `pipeline_preview_budget_exceeded`;
- a target another pipeline already writes, and a system-table target, are refused as arming refuses
  them (HTTP 409 `pipeline_conflict` and `table_is_system`). Registration and every patch already refuse
  both, and the target is unique in storage, so a stored pipeline does not normally reach preview in
  either state; the gate keeps the checks so that it stays the one statement of what arming asks.

Preview changes when the author is told, never what they are told: the refusal is the one arming would
have produced, against the same catalog, without arming anything. Preview SHALL accept no request body
on this kind; a non-empty body is HTTP 422 `pipeline_validation_failed`.

Preview SHALL answer in the shared preview shape (see [pipeline-registry](../pipeline-registry/spec.md),
"The dry-run preview answers in one shape for both kinds"), with a **sample** of what the declaration
produces over the input **as a whole**, deliberately *not* window-restricted. The question a sample
answers is "are these the right numbers", and a window obscures it: a caller cannot judge a declaration
from whatever slice happens to remain unread. `columns` SHALL list each group key as `key` and each
measure as `measure`, with `type` the type the compiled expression yields and `target_type` the type of
the target column it is written to.

`statement` SHALL be the declaration's **portable** `SELECT` in the ADAS SQL dialect, with `query` its
structured-query DSL document (see the shared shape). It SHALL be an aggregate query over the input
entity that:

- projects each group key under its target column name: a plain key as the field, a `trunc` key as
  `date_trunc('<unit>', <column>)`;
- projects each measure under its name as the catalog aggregate over its column (`count(*)` when it has
  none), with `DISTINCT` where the measure declares it;
- renders a measure's own `where` as a `CASE WHEN <where> THEN <column> END` operand, or `THEN 1` for a
  column-less `count`, so the predicate narrows that aggregate alone, as the refresh applies it;
- applies the pipeline's `filter` as its `WHERE`;
- groups by the keys, orders by the keys ascending, and is limited to `aggregate.preview-rows`, capped at
  the query API's row ceiling (1000) so a larger setting still yields a statement the API runs.

The portable statement reproduces what the declaration computes, not how the preview samples it. It
differs from the sampling statement in three ways, and the response SHALL NOT claim otherwise:

- **Order.** The sample is ordered by each group's latest input row, read from the input's version
  column. The portable statement orders by the keys instead, so that two runs of it agree: newest first
  over an input that is still being written returns a different set of groups on every run, and not every
  input exposes its version column to queries. Its rows
  are therefore the same groups as `rows` only when `total_rows` is at most `aggregate.preview-rows`.
  Each group it returns carries the same key and measure values as the sample would for that group.
- **Counting.** It carries no window count, so running it does not reproduce `total_rows`.
- **Cells.** A `trunc` key that the sample carries as a calendar date is returned by the query API as
  its UTC-midnight timestamp.

It also runs under the query budget and the query row limits rather than the preview budget, so a sample
that fits the preview budget can still be refused when the statement is run.

A declaration the dialect cannot express SHALL preview with `statement` and `query` absent and a
`statement_not_portable` note. A `trunc` key whose target column name is also a field of the input entity
is such a declaration: the structured-query DSL resolves a `group_by` name against the entity's fields
first, so the SQL front end refuses the shape as ambiguous. So is any other output the governed query
path would not run with the declaration's meaning. The check SHALL be the query path's own validation
of the rendered query, not a separate list kept beside it. The note's `subject` SHALL name an output whose
target name shadows an input field, where there is one; it is an attribution, and the message gives the
query path's own reason.

A column's `type` SHALL be the type the engine produces for it, which the gate derives from the measure's
function and its input binding:

| Column | `type` |
|---|---|
| `count` | `long` |
| `sum` over an `integer` or `long` column | `long` |
| `sum` over a `decimal` column, and `avg` | `decimal` |
| `min`, `max` | the input column's type |
| `group_uniq_array` | `array` |
| a plain key | the input column's type |
| a `trunc` key | the target column's type where the unit admits it (a day, week or month bucket into `date`), and `timestamp` otherwise |

A `trunc` key whose `type` is `date` SHALL carry its sampled cells as that calendar date (`2026-01-01`),
the value the `date` target stores, rather than as a UTC-midnight timestamp (what a day bucket yields). Only
the sample's cells are converted; the refresh writes the bucket expression unchanged.

The sample SHALL hold at most `aggregate.preview-rows` groups, ordered by each group's **latest input
row**, newest first: the maximum of the input's version column over the group, qualified with the
input table so that a joined enrichment's own version column cannot make it ambiguous, with the group
keys ascending as the tiebreak. The latest-row expression orders the sample and SHALL NOT appear in
`columns` or `rows`. The sampling statement SHALL also count every group it produced, before its `LIMIT`
(a window count over the grouped result), and report that count as `total_rows`. That is the number of
rows the target holds once caught up, and a wrong group key shows up there: tens of millions of rows
where a few hundred were meant. The count SHALL come from the same statement, under the same budget, and
SHALL NOT be a second read.

The window count holds the whole grouped result in memory before the sort and the `LIMIT`, and that step
does not spill to disk as the grouping itself may. A group set too large to hold under the preview budget
SHALL therefore be refused with `pipeline_preview_budget_exceeded` rather than reported as a count. The
refusal is the same signal by another route, and the budget refusal's message SHALL say that a group key
of unexpectedly high cardinality is the likely cause.

Preview SHALL NOT return the statement a refresh would execute. The window a refresh takes (the safety
lag, the seek past a stored cursor, the probed end, the window cap, the enrichment clamp) is **runtime
state**: it depends on where the pipeline is, not on what the declaration says, and the pipeline read
serves it under `state`. A refresh statement rendered without a probe was neither what a refresh runs nor
safe to copy out of a response. The two observed failures were that it had no window cap and that it
dropped the enrichment clamp exactly when the clamp would have stopped the write, so it misled most when
it mattered most. What the declaration contributes to that statement (the select list, the filter and the
grouping) is in the portable `statement`. The enrichment joins are not: the statement names an
enrichment column by its exposed name, and the query path joins for it.

Preview SHALL carry, besides the shared notes:

- `held_by_enrichment`, when an enrichment the declaration reads has no freshness bound yet, so an
  enabled refresh would write nothing until it has one;
- `enrichment_behind`, when the newest matching input row is newer than such an enrichment's freshness
  bound, because the unclamped sample reads those rows' enrichment columns as unmatched (NULL for a
  nullable key or measure column, the type default for an `array` or `map` column and inside the
  filter, since `join_use_nulls` is off) and a refresh would not write them until the enrichment catches
  up. The message SHALL give the gap between the two, so an author can tell ordinary lag from a stalled
  enrichment. It is not computed for an enrichment that has no bound, which `held_by_enrichment` already
  reports;
- `target_type_narrowing`, for a measure or key whose `type` ranks above its target column's type on
  `integer < long < decimal`, or, for a `min` or `max` measure, on `date < timestamp`. A `trunc` key
  whose unit admits its target type is not narrowing;
- `value_out_of_target_range`, for a sampled value the target column's physical type cannot hold — an
  `integer` or `long` outside its width, a `decimal` outside `Decimal(38, 12)`, a `date` outside
  1970–2149, a `timestamp` outside 1900–2299. The insert wraps an out-of-range `integer` or `long` and
  clamps an out-of-range `date` or `timestamp` without an error, but refuses an out-of-range `decimal`
  with `DECIMAL_OVERFLOW`, so the refresh fails and records it in `state.last_error`; the message SHALL
  say which of the two the target's type leads to. The ranges SHALL be the ones the row-write path
  already enforces, through the same predicates;
- `no_matching_rows`, when the sample is empty.

A `disabled` pipeline SHALL NOT be refreshable on demand: `POST /v1/pipelines/{name}/refresh` SHALL be
rejected with HTTP 409. Were the on-demand route to write anyway, `enabled` would describe only the
schedule while the gate it exists to enforce stayed open, and a target could be filled from a declaration
nobody had looked at.

Preview SHALL also serve the `enrich` kind, in the same shape (see
[enrichment-registry](../enrichment-registry/spec.md), "Dry-run preview of an enrich declaration"). That
the `enrich` kind has a dry run does **not** change its registration contract: an `enrich` pipeline is
still registered with the `enabled` it is given, because its declaration is gated by the static
governance gate rather than by a disabled state.

**A derived value SHALL be visible before the pipeline is armed, and it is shown on the read rather than
echoed here.** The derived values are a `trigger.group_by` derived from the target's `ordering_key`, and
every measure `column` resolved from its `name`. Both derivations match by name and neither can detect a
name that means something other than the author intended. The gate derives them on every declaration
write, and the pipeline read serves them expanded. The portable `statement` shows the column each one
resolved to.

#### Scenario: A disabled pipeline cannot be refreshed on demand

- **WHEN** `POST /v1/pipelines/{name}/refresh` is called on a disabled pipeline
- **THEN** the request is rejected with HTTP 409 and the target is unchanged

#### Scenario: Preview returns a typed sample without writing

- **WHEN** `POST /v1/pipelines/{name}/preview` is called on a disabled pipeline
- **THEN** the response carries a bounded sample of rows, `columns` naming each group key as `key` and
  each measure as `measure` with its `type` and `target_type`, the portable `statement` and `query`,
  and `total_rows`
- **AND** the target row count is unchanged

#### Scenario: Preview of an incomplete declaration names what is missing

- **GIVEN** an `aggregate` pipeline registered with `name`, `kind` and `target` alone
- **WHEN** `POST /v1/pipelines/{name}/preview` is called
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed` reporting
  that `trigger.cron` is required — the trigger defaults to `schedule` and declares no cron, and the
  trigger is checked first, exactly as arming checks it — and nothing is compiled or sampled
- **AND WHEN** a `trigger.cron` is added and the pipeline is previewed again
- **THEN** the refusal names the next absent member, its `inputs`

#### Scenario: Preview of a disabled pipeline runs the gate rather than trusting the store

- **GIVEN** a disabled `aggregate` pipeline whose declaration is complete but whose measure binds to a
  target column of an incompatible type
- **WHEN** `POST /v1/pipelines/{name}/preview` is called
- **THEN** the request is rejected with HTTP 422 and error code `pipeline_validation_failed` naming the
  measure and the column, the same refusal arming would give, and no sample is returned

#### Scenario: Preview of an enabled pipeline runs the same full gate

- **GIVEN** an enabled `aggregate` pipeline whose input has since gone `INACTIVE`, or one of whose
  referenced input columns has since been declared `sensitive` while the target column it feeds is not
- **WHEN** `POST /v1/pipelines/{name}/preview` is called
- **THEN** the declaration is gated exactly as it is while disabled — sensitivity propagation, measure
  typing, target binding, determinism and the inactive-input refusal all re-applied — and the drift is
  reported with the status and code arming would give, rather than a sample

#### Scenario: A refusal keeps the status arming gives it

- **WHEN** `POST /v1/pipelines/{name}/preview` is called for a disabled `aggregate` pipeline whose
  measure reads a `sensitive` input column the caller's effective read-column policy hides, as a
  `non_sensitive` selector does
- **THEN** the response is HTTP 403 `column_not_entitled`, not 422, and no sample is read

#### Scenario: Preview carries no refresh statement

- **WHEN** `POST /v1/pipelines/{name}/preview` returns a sample
- **THEN** the response carries the portable `statement` and no `INSERT` statement, and no member
  describing a refresh window

#### Scenario: A form declaration's statement returns the sample's groups

- **GIVEN** a disabled form-declared `aggregate` pipeline over `dial_usage_log` that groups by `deployment`
  and a day `trunc` of `request_time` into `day`, sums `total_tokens` into `tokens`, counts rows into
  `errors` with a measure `where` of `response_status >= 400`, and declares a `filter`; and an input on which
  the declaration yields at most `aggregate.preview-rows` groups
- **WHEN** it is previewed and its `statement` is sent to `POST /v1/queries/execute-sql`
- **THEN** the statement reads `dial_usage_log`, projects `date_trunc('day', request_time)` as `day`, and
  carries the measure predicate as a `CASE` inside `errors`' aggregate and the `filter` as its `WHERE`
- **AND** the query answers the same groups as `rows`, each with the same `deployment`, `tokens` and
  `errors`, and `day` as the UTC-midnight timestamp of the sample's calendar date

#### Scenario: The statement does not reproduce the sample's order or count

- **GIVEN** an `aggregate` pipeline whose input yields more groups than `aggregate.preview-rows`
- **WHEN** it is previewed and its `statement` is run through the query API
- **THEN** the query answers at most `aggregate.preview-rows` groups ordered by the keys ascending, which
  need not be the groups in `rows`
- **AND** it carries no count of every group

#### Scenario: A bucket named like an input field has no portable statement

- **GIVEN** an `aggregate` pipeline whose day `trunc` of `request_time` is written to a target column
  named `request_time`
- **WHEN** it is previewed
- **THEN** the preview returns its sample, `columns` and `total_rows`, carries no `statement` and no
  `query`, and carries a `statement_not_portable` note whose `subject` is `request_time`

#### Scenario: The statement names no column the caller cannot see

- **GIVEN** a caller reading the input under a `non_sensitive` read-column policy, and a declaration that reads
  no sensitive column
- **WHEN** the caller previews it
- **THEN** `statement` and `query` name only fields the caller's own schema discovery lists

#### Scenario: A drained pipeline still previews its whole input

- **WHEN** preview is called on an enabled pipeline whose cursor has reached the end of its input
- **THEN** the sample still reports the declaration's totals over the whole input

#### Scenario: The sample shows the most recently active groups

- **GIVEN** an input whose oldest groups by key are long inactive, and whose newest input rows belong to
  other groups
- **WHEN** the pipeline is previewed
- **THEN** the sample's first rows are the groups holding the newest input rows, and the ordering
  expression is not among the `columns`

#### Scenario: Preview reports an enrichment that lags the input

- **GIVEN** an `aggregate` pipeline reading an enrichment whose freshness bound is older than the
  newest matching input row
- **WHEN** it is previewed
- **THEN** the preview carries an `enrichment_behind` note whose `subject` names the enrichment and
  whose message gives the gap

#### Scenario: Preview reports a refresh an enrichment would hold back

- **GIVEN** a disabled `aggregate` pipeline reading an enrichment that has no freshness bound yet
- **WHEN** it is previewed
- **THEN** the preview succeeds with its sample and carries a `held_by_enrichment` note whose `subject`
  names the enrichment

#### Scenario: Preview warns of a value the target cannot hold

- **GIVEN** an `aggregate` pipeline whose `sum` measure over a `long` input column feeds an `integer`
  target column, and an input on which one group's sum exceeds the 32-bit range
- **WHEN** it is previewed and that group is sampled
- **THEN** the response carries a `target_type_narrowing` note and a `value_out_of_target_range` note,
  each naming the measure's column

#### Scenario: A narrowing binding is noted even when every sampled value fits

- **GIVEN** an `aggregate` pipeline whose `count` measure feeds an `integer` target column
- **WHEN** it is previewed
- **THEN** the response carries a `target_type_narrowing` note naming the column and no
  `value_out_of_target_range` note

#### Scenario: A day bucket into a date column is not narrowing

- **GIVEN** an `aggregate` pipeline whose `trunc` key buckets by day into a `date` target column
- **WHEN** it is previewed
- **THEN** that key's `type` is `date`, its cells are calendar dates, and no `target_type_narrowing`
  note names it

#### Scenario: A group set too large to count is refused, not truncated

- **WHEN** an `aggregate` pipeline whose group key has far more distinct values than its author meant is
  previewed, and the grouped result does not fit the preview budget
- **THEN** the response is HTTP 422 `pipeline_preview_budget_exceeded`, whose message names the
  ceiling and points at the group key's cardinality

#### Scenario: An empty input is explained

- **WHEN** an `aggregate` pipeline whose `filter` matches no input row is previewed
- **THEN** `rows` is `[]`, `total_rows` is `0`, and `notes` carries `no_matching_rows`

#### Scenario: Preview of an enrich pipeline answers in the same shape

- **WHEN** `POST /v1/pipelines/{name}/preview` is called for a pipeline of the `enrich` kind
- **THEN** the response carries `columns`, `rows` and `notes` as an aggregate preview does, carries
  no `total_rows`, and carries no member specific to either kind's declaration

#### Scenario: A derived group key and a defaulted measure column are shown by the read, not the preview

- **GIVEN** an `aggregate` pipeline registered with no `trigger.group_by` and with a measure that
  declared no `column`
- **WHEN** it is read with `GET /v1/pipelines/{name}` and previewed
- **THEN** the read carries the expanded group key and the resolved measure column
- **AND** the preview carries neither, and its portable `statement` groups by that key and aggregates that
  column

### Requirement: The scheduler's system identity holds the narrowest sufficient privileges

The system principal the scheduler elevates to SHALL hold exactly `TABLE_READ` and `TABLE_GET`, each named
explicitly — globally, and nothing else — and SHALL read `all` columns. `TABLE_READ` implies no other
privilege, so `TABLE_GET` is not reached through it and SHALL be named beside it: the same principal resolves
catalog tables at the `TABLE_GET` bar, as when a row policy written as `{"where": ...}` is translated into the
filter it is stored as, against every column the table stores (see
[table-access-control](../table-access-control/spec.md), "A row policy may be written as a SQL condition"), and a
principal without it would fail there in `oidc` mode only. A scheduled refresh resolves its input at the
`TABLE_READ` bar. It SHALL NOT hold
`TABLE_GRANT`, `TABLE_CREATE`, `TABLE_DELETE` or `REGISTRY_ADMIN`, so scheduled work cannot administer
anything, and it SHALL hold no other table privilege.

Reading `all` columns takes no privilege. The principal carries no provider role, so no read-column policy
governs it and no `sensitive` classification hides a column from it (see
[table-access-control](../table-access-control/spec.md), "Column visibility by caller role"); there is no
sensitivity clearance to hold, so its unfiltered read adds nothing to the set this requirement bounds.

Naming the set is what bounds the elevation. Before privileges existed the narrowest grantable thing was
the full administrative role, so the elevation had to be justified in prose rather than by construction;
the justification is now the set itself.

The narrowed principal SHALL be sufficient for every operation a scheduled refresh performs. If
service-layer writes are ever brought under `TABLE_WRITE`, the principal SHALL be extended to hold it,
because a refresh writes its target table.

#### Scenario: A scheduled refresh over a sensitive column succeeds

- **GIVEN** an enabled pipeline whose declaration reads a `sensitive` source column
- **WHEN** the scheduler runs its refresh with no caller present
- **THEN** the refresh executes and writes its target, exactly as an on-demand refresh does

#### Scenario: The system principal cannot administer

- **WHEN** the scheduled work attempts an operation requiring `TABLE_GRANT`, `TABLE_CREATE`,
  `TABLE_DELETE` or `REGISTRY_ADMIN`
- **THEN** the operation is denied, because the system principal holds no such privilege

#### Scenario: The elevated set is closed under implication

- **WHEN** the system principal's authorities are inspected
- **THEN** they are exactly `TABLE_READ` and `TABLE_GET`: `TABLE_READ` implies nothing, so closing the set
  adds no privilege, and `TABLE_GET` is held because it is named, which a check testing exact containment
  requires

#### Scenario: A row policy written as a SQL condition is still translated

- **GIVEN** `oidc` mode and a table `t` with a non-sensitive column `project_id` and a `sensitive` column
  `user_email`, and a caller holding `TABLE_GRANT` on `t` whose own read-column policy on `t` is `non_sensitive`
- **WHEN** it `PUT`s for role `X` an entry with `"rows": {"where": "project_id = 'P-1' AND user_email <> ''"}`
- **THEN** the condition is translated under the system principal, which resolves `t` at the `TABLE_GET` bar
  and sees `user_email`, and the entry is stored with the translated `filter`, which the response carries

### Requirement: An SQL declaration is governed for sensitive columns and enrichment positions as the form path is

The sensitive-column, lineage and enrichment-position rules of the form declaration SHALL apply to
an SQL declaration over **every** column its block references, in the select list, the `WHERE` and the
`GROUP BY`:

- The statement SHALL be resolved at the declaring caller's read entitlement. A column the caller's
  effective read-column policy hides (see [table-access-control](../table-access-control/spec.md), "Column
  visibility by caller role") — a `sensitive` column under a `non_sensitive` selector, or any column an
  explicit list omits — SHALL be refused with HTTP 403 `column_not_entitled`, not reported as an unknown
  column. A `sensitive` column the policy admits SHALL resolve with no further clearance. The system identity
  a scheduled refresh runs under reads `all` columns, so the remaining rules bite for it and for a caller whose
  policy admits every column the statement reads.
- When the statement cannot be planned at all, its text SHALL be checked for **protected** columns it
  mentions: a column of the source, or a qualified column of one of its active enrichments, that the
  caller's effective read-column policy hides. A mentioned protected column SHALL be refused HTTP 403
  `column_not_entitled` rather than the 422 for the planning failure. Every table the check covers SHALL be
  judged by that one rule, so the code does not depend on the order
  the tables are visited in. The mention SHALL be found by an over-approximating token scan of the text,
  so the check fails closed: a protected name anywhere in an unplannable statement answers 403. A planning
  failure whose text mentions no protected column SHALL stay the 422 for the planning failure, for a
  column-restricted caller too: this path does not re-attribute every failure the way a
  pipeline-scoped `filter` parse does (see table-access-control, "Pipeline paths refuse a hidden column"). With no
  declared `inputs`, the check SHALL run against every source table the text names.
- A target column whose select expression reads a `sensitive` column, of the input or of an enrichment,
  SHALL itself be declared `sensitive`, or the declaration SHALL be rejected with HTTP 422
  `pipeline_validation_failed` naming both columns (see **Sensitive-column governance on the aggregate
  path**). Lineage SHALL come from the parsed, inlined select expressions.
- A column read **only in a `CASE WHEN` condition of a `CASE` inside an aggregate's arguments** in a
  measure is a row-membership read, as a form `measures[].where` is. It SHALL be entitlement-gated and
  checked for clampability and aggregatability like every other read, and SHALL be exempt from lineage: it
  decides which rows feed the aggregate, not the value written, so it does not require the target column
  to be `sensitive`. A `CASE` condition in a group key, or in a `CASE` above the aggregate, decides the
  value written and SHALL count for lineage.
- An enrichment the statement reads SHALL be clampable, and one written by a group-triggered pipeline or
  by a pipeline ADAS does not execute SHALL be refused with HTTP 422 naming the enrichment (see **An
  enrichment whose materialized position cannot be established is not aggregatable**).
- The input SHALL carry the version and identity cursor columns a refresh windows over.

#### Scenario: A sensitive column the caller may not see is refused with 403

- **WHEN** a caller reading the input under a `non_sensitive` read-column policy previews or arms an SQL
  declaration whose `WHERE` alone reads the `sensitive` column `jwt_claims`
- **THEN** the response is HTTP 403 `column_not_entitled`, not a 422 for an unknown column

#### Scenario: A sensitive source column landing in a plain target column is refused

- **WHEN** a caller whose effective read-column policy admits `user_email` arms an SQL declaration writing
  `max(user_email)` to a target column not
  declared `sensitive`
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming both columns

#### Scenario: A sensitive column read only in a CASE condition does not need a sensitive target

- **WHEN** a caller entitled to the `sensitive` column `user_email` arms an SQL declaration writing
  `sum(CASE WHEN user_email != '' THEN 1 ELSE 0 END)` to a target column not declared `sensitive`
- **THEN** the declaration is accepted, because the column decides row membership and no value of it is
  written

#### Scenario: A sensitive column in a group key's CASE condition needs a sensitive target

- **WHEN** a caller whose effective read-column policy admits `user_email` arms an SQL declaration grouping by
  `CASE WHEN user_email LIKE '%@example.com%' THEN 'internal' ELSE 'external' END` into a target column not
  declared `sensitive`
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming both columns

#### Scenario: An unplannable statement naming a protected column is refused with 403

- **WHEN** a caller reading the input under a `non_sensitive` read-column policy submits an SQL declaration that
  fails to parse and whose text mentions the `sensitive` source column `jwt_claims`
- **THEN** the response is HTTP 403 `column_not_entitled`, not the 422 for the parse failure

#### Scenario: An unplannable statement naming a policy-hidden column is refused with 403

- **GIVEN** a caller whose explicit read-column list on the source omits the column `user_hash` and the
  `sensitive` column `jwt_claims`
- **WHEN** it submits an SQL declaration that fails to parse and whose text mentions both `jwt_claims` and `user_hash`
- **THEN** the response is HTTP 403 `column_not_entitled`, naming a mentioned column the list omits
- **AND WHEN** it submits an SQL declaration that fails to parse and whose text mentions no protected column
- **THEN** the response is the 422 for the parse failure, not a 403

#### Scenario: A non-clampable enrichment is refused

- **WHEN** the statement reads a column of an enrichment written by a group-triggered pipeline, or by a
  pipeline the Enrichment Runner executes
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` naming the enrichment and the
  reason

#### Scenario: An input with no cursor columns is refused

- **WHEN** the statement's input declares no version or identity column
- **THEN** the request is rejected with HTTP 422 `pipeline_validation_failed` stating that the input cannot
  be windowed

### Requirement: A rollup target's column access is its own

Who may read a rollup target and its sensitive columns SHALL be decided by the target's own access entries — their
privileges and read-column policies — and its readers' mapped defaults, independently
of its input table's and of the enrichments it reads. A role MAY be given `{"selector": "all"}`, or an explicit list
naming a `sensitive` column, on the target while its policy on every table the pipeline reads is `non_sensitive`,
and registration, enable, refresh, access edits and schema edits SHALL NOT compare the target's entries
with theirs. A rollup column derived from a `sensitive` input column SHALL still be declared `sensitive` (see
"Sensitive-column governance on the aggregate path").

#### Scenario: A rollup target may clear a role its input does not

- **GIVEN** an enabled aggregate pipeline whose target carries a `sensitive` column, and on whose input `analysts`
  read under a `non_sensitive` read-column policy
- **WHEN** an operator sets `analysts`' entry on the rollup target to `read` with `columns` `{"selector": "all"}`
- **THEN** the request succeeds, and the pipeline's next refresh succeeds

#### Scenario: Flagging a column sensitive on such a target is accepted

- **GIVEN** the same rollup target, whose entry for `analysts` carries `columns` `{"selector": "all"}`
- **WHEN** a caller holding `TABLE_MODIFY` on the target, and no other privilege on it, marks another target
  column `sensitive`
- **THEN** the request succeeds
