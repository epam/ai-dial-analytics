# Spec Delta

## ADDED Requirements

### Requirement: Pull-sources setting

The `pull-sources` setting SHALL list what a `pull` pipeline may read (see [pull-pipeline](../pull-pipeline/spec.md)), as
`{"sources": [{"connection": string, "path": string}]}`, served in the order written with `updated_at` and `updated_by`. A
`connection` is a name that the Enrichment Runner's configuration resolves to an address and a key; ADAS SHALL NOT know
either. An empty list SHALL be valid and mean the same as an absent setting: no source is allowed.
`GET /v1/settings/pull-sources` SHALL answer the stored setting, or `404` `setting_not_found`. `PUT` SHALL replace it whole.

#### Scenario: A stored list reads back as written

- **WHEN** `PUT /v1/settings/pull-sources` writes `{"sources": [{"connection": "dial-core", "path":
  "v1/admin/spending-limits"}]}`
- **THEN** `GET /v1/settings/pull-sources` returns that pair with `updated_at` and `updated_by`

#### Scenario: Never written

- **WHEN** the setting has never been written
- **THEN** `GET` answers `404` `setting_not_found`, and no `pull` pipeline can be enabled

### Requirement: Pull-sources validation

`PUT /v1/settings/pull-sources` SHALL be refused with `422` `validation_error`, storing nothing and naming the entry by its
index, when `sources` is missing or `null`, lists more than 100 pairs or repeats a pair; when a `connection` does not match
`^[a-z][a-z0-9_-]{0,63}$`; or when a `path` violates the route grammar of "A transform may call a DIAL application route"
(see [enrichment-registry](../enrichment-registry/spec.md)): relative, no `..`, no query string. A declaration's
`source.connection` and `source.path` SHALL follow the same two rules.

#### Scenario: A path with a leading slash

- **WHEN** the body lists the path `/v1/admin/spending-limits`
- **THEN** the response is `422` `validation_error` naming `sources[0].path`

#### Scenario: A traversing path

- **WHEN** the body lists the path `v1/../keys`
- **THEN** the response is `422` `validation_error` naming `sources[0].path`, and nothing is stored

#### Scenario: A path with a query string

- **WHEN** the body lists the path `v1/admin/spending-limits?full=true`
- **THEN** the response is `422` `validation_error` naming `sources[0].path`

### Requirement: An allowed source in use cannot be removed

A `PUT /v1/settings/pull-sources` that drops a pair an enabled `pull` pipeline declares SHALL be refused with `409`
`pull_source_in_use`, naming every such pipeline and storing nothing. The write and an arming pipeline write SHALL be
serialized, so that every enabled `pull` pipeline's pair is allowed at all times.

#### Scenario: The pair is in use

- **GIVEN** an enabled `pull` pipeline that reads `(dial-core, v1/admin/spending-limits)`
- **WHEN** `PUT /v1/settings/pull-sources` writes `{"sources": []}`
- **THEN** the response is `409` `pull_source_in_use` naming the pipeline, and the stored setting is unchanged

#### Scenario: The pipeline is disabled first

- **WHEN** that pipeline is disabled and the same `PUT` is sent
- **THEN** the response is `200`, and enabling the pipeline afterwards is `422` `pipeline_validation_failed`

#### Scenario: Arming and removal at the same time

- **WHEN** a patch enabling the pipeline and a `PUT` dropping its pair run concurrently
- **THEN** exactly one of them succeeds

## MODIFIED Requirements

### Requirement: Instance setting storage model

The system SHALL store instance settings in the PostgreSQL catalog, one document per setting name, with at
most one value per setting per ADAS instance. Each stored setting SHALL carry its `value` (the setting's
body), `updated_at` (the server time of the last successful write) and `updated_by` (the identity that made
it). The set of setting names SHALL be closed and defined by the service. The setting names SHALL be exactly
`sessions-source`, `app-routes` and `pull-sources`, and a path under `/v1/settings/` naming any other SHALL answer `404
not_found`. A setting that has never been written SHALL be **absent**, not stored with a default.

`updated_by` SHALL be the writing caller's principal name, as dashboards and saved queries record their
author; it SHALL NOT be the caller's email, which the audit feed shows only to `AUDIT_READ` holders, while
the setting is read by every `SETTINGS_READ` holder. Under `security.mode=none` it SHALL be `null`. Neither `updated_at` nor `updated_by` SHALL be accepted from
a request body.

#### Scenario: A never-written setting is absent

- **WHEN** no `PUT /v1/settings/sessions-source` has ever succeeded on the instance
- **THEN** `GET /v1/settings/sessions-source` responds `404` with error code `setting_not_found`

#### Scenario: A write stamps time and author

- **WHEN** a caller with principal `admin` whose token carries the email `admin@example.com` writes the setting
- **THEN** the response and every subsequent read carry `updated_by` `"admin"`, not the email, and an
  ISO-8601 `updated_at` equal to the time of that write

#### Scenario: Unauthenticated mode stores no author

- **WHEN** the setting is written with `security.mode=none`
- **THEN** the stored setting carries `updated_by` `null`

#### Scenario: The two settings are stored independently

- **WHEN** `app-routes` is written on an instance where `sessions-source` is stored
- **THEN** `GET /v1/settings/sessions-source` still returns its own body, `updated_at` and `updated_by`,
  unchanged

### Requirement: Settings authorization

`GET /v1/settings/{setting}` SHALL require `SETTINGS_READ` and `PUT /v1/settings/{setting}` SHALL require
`SETTINGS_WRITE`, for `sessions-source`, `app-routes` and `pull-sources` alike. Both are global-only privileges (see
`authentication`). A caller lacking the required privilege SHALL receive `403 forbidden`. A missing read
privilege on the setting is not a non-disclosure case, because the setting's existence is a fact of the
instance, not something the caller named.

A read SHALL NOT be filtered by the caller's table privileges: a `SETTINGS_READ` holder SHALL see the stored
`base_table` and role field names even when it may not list that table. This is a stated trade-off — the
setting is instance configuration authored by an administrator for every analyst — and reading the data the
setting points at still requires `TABLE_READ` on the query path. Likewise a `SETTINGS_READ` holder SHALL see
every allowed `(deployment, route)` pair, which names applications but carries no row data, and every allowed
`(connection, path)` pair, which carries neither the connection's address nor its key.

#### Scenario: An analyst bundle reads the setting

- **WHEN** a caller holding `READ_ONLY_ANALYTIC` reads `GET /v1/settings/sessions-source` while a setting is
  stored
- **THEN** the response is `200` with the stored setting

#### Scenario: An analyst bundle cannot write the setting

- **WHEN** a caller holding `READ_ONLY_ANALYTIC` sends `PUT /v1/settings/sessions-source`
- **THEN** the response is `403` with error code `forbidden`, no catalog validation result is disclosed,
  and nothing is stored

#### Scenario: A full administrator writes the setting

- **WHEN** a caller holding `FULL_ADMIN` sends a valid `PUT /v1/settings/sessions-source`
- **THEN** the response is `200` with the stored setting

#### Scenario: A caller without a settings privilege cannot read

- **WHEN** a caller whose roles map to `TABLE_READ` alone reads `GET /v1/settings/sessions-source`
- **THEN** the response is `403` with error code `forbidden`

#### Scenario: An analyst bundle cannot write the source allowlist

- **WHEN** a caller holding `READ_ONLY_ANALYTIC` sends `PUT /v1/settings/pull-sources`
- **THEN** the response is `403` with error code `forbidden`, and nothing is stored

#### Scenario: An analyst bundle cannot write the route allowlist

- **WHEN** a caller holding `READ_ONLY_ANALYTIC` sends `PUT /v1/settings/app-routes`
- **THEN** the response is `403` with error code `forbidden`, and nothing is stored
