# Tasks

## 1. Storage

- [x] 1.1 Add the PostgreSQL migration (V72, or the next free number): admit `PULL` in `pipeline_kind_check`, in
  `pipeline_input_required_unless_enrich` and in `pipeline_armed_is_complete`; require `SCHEDULE` for `PULL`; admit
  `pull-sources` in `instance_setting_name_check`; add `pipeline.last_completed_at`. Verify with a migration test that an
  armed `PULL` row without an input is stored, one with a `GROUP` trigger is refused, and existing rows are unchanged.
- [x] 1.2 Add the ClickHouse migration (V25, or the next free number) that creates `pull_runs`: replicated engine with
  deduplication off, monthly partitions, ordered by `(pipeline, started_at, run_id)`, one-year TTL. Register it in the
  PostgreSQL migration as a `system` source with `digest` and `approved_by` sensitive. Verify that it is listed, queryable, and
  refuses `POST /v1/tables/pull_runs/rows` with 409.

## 2. The kind

- [x] 2.1 Add `PipelineKind.PULL` and `PullSpec`, and the codec case. Go through every use of `PipelineKind` in `src/main` and
  decide it for `PULL`, above all where the code treats "not aggregate" as enrich. Verify with a codec round-trip test and
  a test that neither the aggregate scheduler nor the `kind=enrich` feed returns a `PULL` row.
- [x] 2.2 Add `source`, `columns`, `write` and `guards` to the request and read DTOs and to the cross-kind refusals, with the
  defaults filled in on `view=compiled`. Verify with integration tests for the scenarios of "Pull declaration" and "Members of
  another kind are refused".
- [x] 2.3 Add the arming gate, and refuse `enabled: true` on registration and a re-declaration while enabled. Verify with one
  test per rule of "Arming a pull pipeline" and the scenarios of "An enabled pull pipeline cannot be re-declared".
- [x] 2.4 Refuse a `pull` pipeline on `/preview`, `/refresh`, `/scan`, `/group-rows`, `/materialize`, `/rows` and `/trial-input`.
  Verify with one test per endpoint.
- [x] 2.5 Verify with integration tests that a declaration change and an enable are audited, that a revision read returns the
  previous `columns`, and that a runtime state write records nothing.

## 3. The allowlist setting

- [x] 3.1 Add `GET`/`PUT /v1/settings/pull-sources` with its validator, reusing the route grammar for the path. Verify with the
  scenarios of "Pull-sources setting" and "Pull-sources validation".
- [x] 3.2 Add the in-use check and serialize it with arming through an advisory lock of its own. Verify with the scenarios of "An
  allowed source in use cannot be removed", the concurrent one included.

## 4. Comparison

- [x] 4.1 Map the document to rows: member paths, absent against null, `expect`, `as_of`, the record limit, duplicate keys, and
  numbers that keep their digits. Verify with unit tests for "Snapshot format and age" and "Record validation".
- [x] 4.2 Give the shared row checks a mode whose messages carry no value, and use it here. Verify with a test that sends a marker
  string in every column type and finds it in no response, log line or `last_error`.
- [x] 4.3 Compare by key with stored values in canonical form. Verify with unit tests per column type, among them `200` against
  `200.00`, a timestamp finer than a millisecond, and arrays.
- [x] 4.4 Build versions: `valid_from`, `valid_to`, `valid_from_source`, the repair of several open rows, and deferral. Verify with
  unit tests for "History of a record", "Start of a version" and "An older view cannot undo a version".
- [x] 4.5 Compute the digest and the guards. Verify that record order and the clock do not change the digest, that every changed
  value, edit time and the generation do, and that 20 of 100 passes where 21 of 100 is held.

## 5. The snapshot endpoint

- [x] 5.1 Add `pull.max-records` and `pull.max-request-bytes`, with one row each in `docs/configuration.md`. Enforce the byte limit
  before the body is parsed. Verify with a test that a larger body is 413 with and without a `Content-Length`.
- [x] 5.2 Add the per-pipeline lock and the read of current rows on the primary, after syncing the target. Verify with two
  overlapping posts, and with a `multiReplicaTest` case for "A new primary does not repeat a snapshot change".
- [x] 5.3 Add the single-block insert and the run record. Verify with a run at the record limit in `history` mode that creates one
  part, and with injected failures before the insert and before the run record.
- [x] 5.4 Add `POST /v1/pipelines/{name}/snapshot` with the check order, the outcomes and approval. Run `./gradlew updateOpenApi`.
  Verify with integration tests for "Snapshot request", "Snapshot checks and their order", "A change is written after a second
  fetch confirms it", "Snapshot response", "Latest mode" and "Guards hold a suspicious change", authorization in `oidc` mode
  included.
- [x] 5.5 Add `POST /v1/pipelines/{name}/snapshot/preview`. Run `./gradlew updateOpenApi`. Verify with the scenarios of "Dry run",
  and that neither the target nor `pull_runs` gains a row.
- [x] 5.6 Load-test one run at the record limit, with a document of tens of MB. Record the needed heap and time in
  `docs/pull-pipelines.md` in order-of-magnitude terms, and lower the default byte limit if it does not fit the default heap.

## 6. State, metrics and operator docs

- [x] 6.1 Write `last_run_at`, `last_completed_at` and `last_error`, and serve them in `state`. Verify with the scenarios of "State of
  a pull pipeline".
- [x] 6.2 Add the staleness gauge, read from PostgreSQL once a minute, and the outcome and refusal counters; drop them on disable
  and on both delete paths. Verify with the scenarios of "Pull metrics".
- [x] 6.3 Write `docs/pull-pipelines.md`: a full example with its tables, the choice of `max_age` and `confirm_after`, approving a held
  run, and a Prometheus alert rule on the gauge. Link it from `README.md`. Verify that the example passes a dry run in a test.

## 7. Catalog export and import

- [x] 7.1 Raise the bundle's `format_version` to 5 and carry `pull` pipelines. Verify an export and import round trip, that a
  version 4 bundle still imports, and that the recommended catalog still imports.
- [x] 7.2 Handle `OVERWRITE`: disable before a re-declaration, keep the target-owned members, and report `env_specific` and
  `armable`. Verify with the new scenarios of the `catalog-export-import` delta.

## 8. Contract version and release

- [x] 8.1 Raise `RunnerContract.VERSION` to 8, pin the feed members and the two endpoints' shapes in `RunnerContractShapeTest`, and
  require the header on both. Verify that a caller declaring 7 is refused on every runner endpoint.
- [x] 8.2 Update the upgrade notes: the paired release and its order, the `pull_runs` name conflict, the bundle version, and the
  rollback. Update the endpoint and audit lines in `CLAUDE.md` and `openspec/config.yaml`. Verify that the links resolve.

## 9. Verification

- [x] 9.1 `perl .claude/skills/pr-ready/openspec-validate.pl add-pull-pipelines` exits 0, and
  `perl .claude/skills/pr-ready/hygiene-sweep.pl` reports no real hit on the added text.
- [x] 9.2 `./gradlew multiReplicaTest` passes on the oldest and the newest supported ClickHouse version.
- [x] 9.3 `./gradlew clean build` passes.

## Workflow follow-up

- Merge group 8 together with the Runner's matching change.
- Archive the change with `/openspec-archive-change` once the pull request is reviewed.
