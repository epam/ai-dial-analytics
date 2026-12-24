## MODIFIED Requirements

### Requirement: Sessions-source validation

`PUT /v1/settings/sessions-source` SHALL validate the body against the catalog before storing it, and SHALL
reject it with `422` and error code `validation_error`, storing nothing and leaving any previously stored
value unchanged, when:

- `base_table` is missing or names no `ACTIVE` `source` table — an enrichment, a table that is not
  materialized, or a table that does not exist;
- `roles`, `roles.session_id` or `roles.time` is missing or `null`;
- a bound role names a field absent from `base_table`'s flat schema;
- a bound field's type is not accepted for its role;
- a bound field is `array`-typed, or is a projection-only (computed) field;
- a bound field is sensitive, even when the writer's effective read-column policy admits it and so the
  writer sees it: the setting is read by every analyst, and a caller reading under the `non_sensitive`
  selector has no such field to query.

Validation SHALL use the entity's flat schema **as the writing caller may see it** at `TABLE_READ`, under
the writer's effective read-column policy — the bar of `GET /v1/queries/entities/schema/{name}` — so a table
the caller may not read and a column its effective read-column policy excludes (a sensitive column under the
`non_sensitive` selector, or an enrichment column the source's policy does not admit) SHALL each be reported
exactly as though it did not exist. `TABLE_GET` alone SHALL NOT make `base_table` resolvable. The message
SHALL name the offending member (`base_table` or `roles.<role>`) and, for a type
mismatch, the field's type and the accepted types. The message SHALL NOT distinguish a hidden table or field
from an absent one.

A body carrying `updated_at`, `updated_by`, or any member not defined above (at the top level or inside
`roles`) SHALL be rejected with `400`, naming the member.

The system SHALL NOT check that `base_table` shares a session identifier with `dial_usage_log`.

#### Scenario: A valid setting is stored

- **WHEN** an administrator writes `base_table` `sessions_rollup` with `session_id` bound to a `string`
  column, `time` to a `timestamp` column, `cost` to a `decimal` column and `turns` to a `long` column
- **THEN** the response is `200` with the stored setting, and a following `GET` returns the same body

#### Scenario: An unknown base table is refused

- **WHEN** the body names a `base_table` that is not in the catalog
- **THEN** the response is `422` with error code `validation_error` naming `base_table`, and the stored
  value is unchanged

#### Scenario: An enrichment table is not a base table

- **WHEN** the body names an enrichment table as `base_table`
- **THEN** the response is `422` with error code `validation_error` naming `base_table`

#### Scenario: An unknown field is refused

- **WHEN** `roles.project` names a field that is not in the entity's flat schema
- **THEN** the response is `422` with error code `validation_error` naming `roles.project`

#### Scenario: A type mismatch is refused

- **WHEN** `roles.time` names a `string` field
- **THEN** the response is `422` with error code `validation_error` naming `roles.time`, the field's type
  `string`, and the accepted type `timestamp`

#### Scenario: An array field is refused

- **WHEN** `roles.project` names an `array` field whose element type is `string`
- **THEN** the response is `422` with error code `validation_error` naming `roles.project`

#### Scenario: A projection-only field is refused

- **WHEN** `roles.title` names a projection-only (computed) field
- **THEN** the response is `422` with error code `validation_error` naming `roles.title` as projection-only

#### Scenario: A uuid field is not a session identifier

- **WHEN** `roles.session_id` names a `uuid` field
- **THEN** the response is `422` with error code `validation_error` naming `roles.session_id`, the field's
  type `uuid`, and the accepted type `string`

#### Scenario: A sensitive field is refused even for a writer reading all columns

- **WHEN** a writer whose effective read-column policy on `base_table` admits its sensitive columns (the `all`
  selector) binds `roles.title` to one of them
- **THEN** the response is `422` with error code `validation_error` naming `roles.title` as sensitive, and
  nothing is stored

#### Scenario: A required role is missing

- **WHEN** the body omits `roles.session_id`, or sends it as `null`
- **THEN** the response is `422` with error code `validation_error` naming `roles.session_id`

#### Scenario: A field hidden from the writer is reported as unknown

- **WHEN** a writer reading `base_table` under the `non_sensitive` selector binds a role to one of its
  sensitive columns
- **THEN** the response is `422` with error code `validation_error` and the same message an absent field
  produces

#### Scenario: A base table the writer may get but not read is unknown

- **WHEN** a writer holding `SETTINGS_WRITE` and `TABLE_GET` on `base_table`, but no `TABLE_READ` on it,
  writes the setting
- **THEN** the response is `422` with error code `validation_error` naming `base_table`, with the same message
  a table absent from the catalog produces, and nothing is stored

#### Scenario: Response-only members are rejected in a request

- **WHEN** the body carries `updated_by`
- **THEN** the response is `400` naming `updated_by`, and nothing is stored
