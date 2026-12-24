# Spec Delta

## ADDED Requirements

### Requirement: A first version column signals the pipelines that read the source

Declaring the `version_column` of a source that had none, and an import's rollback of that declaration, SHALL each advance
the `generation` and `updated_at` of every `enrich` pipeline whose read source is that table, enabled or not, in the
transaction that writes the table. The logged cause SHALL be `version_column_repoint`. No other pipeline SHALL be bumped:
neither an `aggregate` pipeline, nor an `enrich` pipeline that targets an enrichment of the table but declares another
read source.

#### Scenario: A reading pipeline reaches the runner with the new name

- **GIVEN** an `enrich` pipeline that declares no `inputs` and targets an enrichment of `sessions`, which has no version
  column
- **WHEN** `sessions` is given `version_column` `_updated_at`
- **THEN** the pipeline's `generation` is one higher, and a feed read with `updated_since` set before the change returns it
  with `version_column` `_updated_at`

#### Scenario: A pipeline reading another table is not bumped

- **GIVEN** an `enrich` pipeline that targets an enrichment of `sessions` and declares `inputs: ["dial_usage_log"]`, and an
  `aggregate` pipeline that writes `sessions`
- **WHEN** `sessions` is given `version_column` `_updated_at`
- **THEN** neither pipeline's `generation` nor `updated_at` moves
