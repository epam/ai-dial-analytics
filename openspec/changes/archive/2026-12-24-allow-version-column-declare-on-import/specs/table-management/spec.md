# Spec Delta

## ADDED Requirements

### Requirement: Declare the version column of a materialized source

`PATCH /v1/tables/{name}/schema` SHALL also accept an optional `version_column`, the physical name of a column, and SHALL
store it when the table is a `source` that stores none. The name SHALL meet the rules of "Define and materialize a table
schema", judged against the caller-visible columns as the request's other operations leave them. Absent or null SHALL
leave the stored value unchanged, and the stored value itself SHALL be a no-op. The member SHALL contribute no `ALTER`
command. Every refusal SHALL be 422 `validation_error`, with nothing applied.

#### Scenario: An upsert table gains the engine version

- **GIVEN** an `ACTIVE` `upsert_by_key` source `sessions` with `identity_column` `client_session_id` and no `version_column`
- **WHEN** a caller holding `TABLE_MODIFY` patches its schema with `{"version_column": "_updated_at"}`
- **THEN** the response is `200` with `version_column` `_updated_at`, no ClickHouse `ALTER` is issued, and the table's rows
  are unchanged
- **AND** a pipeline reading `sessions` can be scanned

#### Scenario: Sending the stored value again changes nothing

- **WHEN** the same patch is sent a second time
- **THEN** the response is `200`, no audit revision is written and no pipeline's `generation` moves

#### Scenario: A stored version column cannot be changed or cleared

- **GIVEN** a source whose `version_column` is `seen_at`
- **WHEN** its schema is patched with `version_column` `updated_at`, or with a blank `version_column`
- **THEN** the request is refused with 422 `validation_error` and the stored value stays `seen_at`

#### Scenario: A column that cannot order the scan is refused

- **WHEN** a source without a version column is patched with a `version_column` that is not one of its columns, is not a
  `timestamp`, is nullable or is `sensitive`, or with `_updated_at` on an `append` source
- **THEN** the request is refused with 422 `validation_error`, naming the rule that failed

#### Scenario: A hidden column reads as undeclared

- **GIVEN** a source without a version column whose column `seen_at` a column policy hides from the caller
- **WHEN** the caller patches `version_column` `seen_at`
- **THEN** the request is refused with the message an undeclared column gets

#### Scenario: An enrichment declares none

- **WHEN** an `ACTIVE` enrichment is patched with a `version_column`
- **THEN** the request is refused with 422 `validation_error`, saying an enrichment does not accept the member

#### Scenario: The request's other operations are taken into account

- **GIVEN** a source without a version column
- **WHEN** one patch renames its non-nullable `timestamp` column `seen` to `seen_at` and declares `version_column` `seen_at`
- **THEN** both are applied
- **AND WHEN** a patch instead drops the column it declares, or marks it `sensitive`
- **THEN** the request is refused with 422 `validation_error` and neither operation is applied

#### Scenario: The identity column stays fixed

- **WHEN** `PATCH /v1/tables/{name}/schema` carries `identity_column`
- **THEN** the request is refused with `400`, naming the unknown member
