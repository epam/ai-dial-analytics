## Why

`dial_usage_log.event_kind` comes from the `classify-event-kind` deriver. The deriver checks the request URI for four
substrings: `/chat/completions`, `/embeddings`, `/mcp` and `/route/`. DIAL Core also serves the provider-native model
APIs, and calls to them fall through to `""`. The Anthropic Messages API (`/anthropic/v1/messages`) is what Claude Code
and other Anthropic-SDK clients call. The OpenAI Responses API (`/openai/v1/responses`) is what Codex and other
Responses clients call. Those rows carry tokens, prompt-cache reads and writes, and a price, like any chat completion.
Agentic coding clients send a large share of the cached-prompt traffic, and they use exactly these APIs. So every
analysis scoped to `event_kind = 'llm_call'` under-counts model usage, cost and cache effectiveness, and the gap grows
as traffic moves to native-API clients.

Two neighbouring paths also land in `""` today, and the change classifies them on purpose:
`/anthropic/v1/messages/count_tokens`, a token-counting call with no generation and no price, and Core's rating
endpoint `/v1/{id}/rate`. The `data-sync` spec names the classifier but does not list its rules, so no new kind can
be tested against it.

## What Changes

- `classify-event-kind` gains three rules. Each matches the whole path, with the query string ignored, against the
  path on which DIAL Core serves the API (its `RouteTemplate`). The rules apply only to a URI that none of the four
  existing rules matches:
  - `/anthropic/v1/messages`, `/openai/v1/responses` and `/openai/responses` → `llm_call`.
  - `/anthropic/v1/messages/count_tokens` → a new kind, `count_tokens`. It never becomes `llm_call`.
  - `/v1/{id}/rate` → a new kind, `rate`.
  - Anything else still yields `""`.
- The four existing rules, their order and their substring matching are unchanged. A row whose kind is not blank
  today keeps its kind when its blob is ingested again. Only rows whose kind is blank can change.
- The `data-sync` spec gains a requirement that lists every rule in evaluation order, with a scenario per kind. It
  also states how stored history picks up the new kinds: a `data-sync` backfill with `includeIngested: true` over the
  affected days, where the source blobs still exist. Without one, rows ingested earlier keep `""`.
- The catalog description of `dial_usage_log.event_kind` lists the two new kinds. A new catalog migration updates
  only the text the seeding migration wrote, so a description an operator has edited stays as it is.
- The Grafana dashboard panel descriptions that enumerate `event_kind` values, or explain the blank kind, are updated.

**Effect on consumers (not breaking, but visible).** A query that filters on `event_kind = 'llm_call'` now counts
native-API calls. These are the rows it was meant to count, so its counts, tokens, cost and cache ratios rise from
the deploy onward, and on backfilled days. A query that groups by `event_kind` shows fewer blank rows and two new
values. Spend and request totals that do not filter on the kind are unchanged. The `rate_analytics` emit predicate
does not read `event_kind` and is unchanged.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `data-sync`: a new requirement pins the event-kind classification rules: the URI → kind table, rule order, path
  matching with the query string ignored, the guarantee that a row with a non-blank kind never changes kind, and
  how history is reclassified.
- `table-management`: a new requirement that the `event_kind` catalog description lists every kind the classifier
  yields, corrected by a migration that keeps an operator's edited text.

## Impact

- **Code:** `DeriverRegistry.classifyEventKind`. The Core path patterns now exist in two places, so the shared
  patterns move out of the inline-files `ApiClassifier` into one class both read (see design).
- **Catalog:** a new PostgreSQL migration `V64__event_kind_description.sql`. No ClickHouse DDL, and no mapping or
  configuration change. `event_kind` stays a `LowCardinality(String)`, so no new value needs a schema change.
- **No `/v1` contract change.** Schema discovery shows the new description.
- **Tests:** `DeriverRegistryTest` (one case per URI shape, with and without query strings, and the old rules
  unchanged), a `MappingEngineTest` row assertion, and a catalog-migration test for the description.
- **Docs:** `docs/column-mapping.md` (the deriver row), `docs/release-0.25-upgrade.md` (what moves out of `""`, and
  the optional backfill), and the descriptions in `grafana/dashboards/adas-agentic-depth.json` and
  `adas-cost-and-model-mix.json`.
- **Not in scope:**
  - Re-matching the four existing rules to Core's paths. That would move application-route rows that end in
    `/chat/completions` out of `llm_call`, which is a breaking change of its own.
  - Classifying global routes as `route`.
  - Classifying the other Responses endpoints (`/openai/v1/responses/{id}`, `/cancel`).
  - Classifying legacy text completions (`/openai/deployments/{id}/completions`). It is a deprecated API, not one
    of the native APIs this change adds, so it stays `""` until a change of its own labels it.
  - Bulk cost recalculation.
