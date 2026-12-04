## ADDED Requirements

### Requirement: The event kind description lists every kind

The catalog description of `dial_usage_log.event_kind` SHALL name every non-blank value that the default mapping's
classifier yields: `llm_call`, `embedding`, `mcp`, `route`, `count_tokens` and `rate`. It SHALL say that the value is
empty when no rule matches. It SHALL say that Anthropic Messages and OpenAI Responses calls are `llm_call`, and that
rows ingested before the classifier recognized them keep an empty kind until they are re-ingested. An update that corrects the
description SHALL replace only the text the seeding migration wrote, so a description an operator has edited since
stays as it is.

#### Scenario: The seeded description is corrected

- **WHEN** the catalog migrations run on a catalog that holds the `event_kind` description the earlier migration
  seeded
- **THEN** the description names `count_tokens` and `rate` alongside the four earlier kinds, and says that rows
  ingested before the change keep an empty kind until they are re-ingested

#### Scenario: An edited description is kept

- **WHEN** an operator has changed the `event_kind` description before the migration runs
- **THEN** the migration leaves the operator's text unchanged
