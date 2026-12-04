## Context

`DeriverRegistry.classifyEventKind` lower-cases the request URI and tests four substrings in order:
`/chat/completions`, `/embeddings`, `/mcp` and `/route/`. Anything else is `""`. In the stored data, a large share of
the blank-kind rows are calls to `/anthropic/v1/messages` (often with `?beta=true`) and to `/openai/v1/responses`
(with or without `?beta=true` or `api-version`). Those rows carry a large share of all prompt and cached-prompt
tokens. The rest of the blank rows are `count_tokens` calls, `/v1/{id}/rate` calls, and global routes with arbitrary
paths.

The inline-files feature already copies DIAL Core's route patterns: `sync.inline.ApiClassifier` holds anchored copies
of `RouteTemplate`'s `LLM_RESPONSES_API`, `LLM_RESPONSES_API_UNVERSIONED`, `LLM_MESSAGES_API_COUNT_TOKENS` and
`LLM_MESSAGES_API`, in Core's order, and matches them on the path with the query string removed. Core serves
ratings from `RATE_RESPONSE`, `^/+v1/(?<id>.+?)/rate$`, which it registers for `POST` ahead of the MCP-proxy
templates.

`event_kind` is a `LowCardinality(String)`. It is tagged `dimension`, and dashboards, saved queries and enrichment
filters read it. Two bundled Grafana dashboards filter or group on it: `adas-agentic-depth` counts
`event_kind = 'llm_call'` per hour and per trace, and `adas-cost-and-model-mix` groups spend by deployment × kind,
with a blank kind shown as `unlabelled`. No recommended-catalog pipeline filters on it.

## Goals / Non-Goals

**Goals:**
- Native Anthropic Messages and OpenAI Responses calls ingest as `llm_call`, with or without a query string.
- `count_tokens` and rating calls get kinds of their own, so nothing lands in `""` by accident.
- No row whose kind is not blank changes kind, so a re-ingest or backfill only moves rows out of `""`.
- The full rule table is specified and tested.

**Non-Goals:**
- Re-matching the four existing substring rules to Core's paths.
- Classifying global routes, which have no fixed path, as `route`.
- Reclassifying history automatically.

## Decisions

### D1. New rules match Core's paths exactly, and run after the substring rules

The three new rules match the whole path, query string removed, against Core's `RouteTemplate` regexes. They run
only when none of the four substring rules matched.

- *Why exact paths:* a global route can have any path an operator chooses, `/claude_code_router/v1/messages` for
  example. A substring or suffix rule for `/v1/messages` would label such a route as a model call. The inline-files
  spec rejects this guess for the same reason. Matching Core's own paths is the only signal that the call reached
  Core's Messages or Responses controller. That controller records the tokens and the price.
- *Why after the substring rules:* the existing rules have known quirks. An application-route URI ending in
  `/chat/completions` is `llm_call`, and an application id containing `/mcp` makes a rating `mcp`. Changing that
  would reclassify existing non-blank rows, and dashboards that count them would change meaning silently. Running
  the new rules last limits the change to rows whose kind is blank today. This is what makes the backfill safe to
  recommend.
- *Alternative rejected: one Core-faithful classifier for all kinds.* It is cleaner and would fix the quirks, but it
  is a breaking reclassification, and the issue does not ask for it.
- *Alternative rejected: classify by "has token usage".* Embeddings carry tokens and failed LLM calls carry none, and
  the kind would then depend on the provider's accounting rather than on what was called.
- *Alternative rejected: leave `event_kind` alone and let consumers filter on `request_uri`.* Every consumer would
  re-implement the rules, and their copies would drift. A Class-1 enrichment would fix history but would leave the
  raw column wrong for direct readers.

### D2. One copy of Core's route patterns

The Messages and Responses patterns would otherwise exist twice, in `ApiClassifier` and in the deriver, and drift
when Core adds a path. Move the anchored patterns into one package-neutral class. A working name is
`sync.CoreRoute`, an enum named after Core's templates: `LLM_RESPONSES_API`, `LLM_RESPONSES_API_UNVERSIONED`,
`LLM_MESSAGES_API_COUNT_TOKENS`, `LLM_MESSAGES_API`, `RATE_RESPONSE`, plus the chat, embeddings and MCP ones
`ApiClassifier` already uses. The class gets a single `match(uri)` that strips the query string. `ApiClassifier`
maps a `CoreRoute` to an `Api`, and its behaviour does not change. The deriver maps `CoreRoute` to a kind for the
path rules. `ApiClassifierTest` keeps passing unchanged, which shows the refactor is neutral.

`RATE_RESPONSE` is new to the shared table. `ApiClassifier` maps it to no `Api`, because a rating body carries no
inline files.

### D3. Kind names `count_tokens` and `rate`

`count_tokens` is the name of Core's endpoint and the name Anthropic gives it, so a reader who knows either
recognises it. `rate` matches the endpoint and the `rate_analytics` table. Neither name collides with an existing
kind. `LowCardinality(String)` needs no DDL for a new value.

### D4. The rate rule is path-only and leaves the `rate_analytics` predicate alone

Core serves `RATE_RESPONSE` for `POST` only. The deriver still classifies by URI alone, as the spec has always said,
so a `GET` to `/v1/x/rate` would also read `rate`. Core answers no such call as a rating, and DIAL clients send
none. The `rate_analytics` predicate (`ends-with /rate`, `POST`, 2xx) stays as it is. It decides what counts as a
rating, while `event_kind` only labels the hop.

### D5. History is reclassified by a backfill, not a mutation

No migration runs `ALTER TABLE … UPDATE` on `dial_usage_log`. A mutation rewrites every part of a table holding
millions of rows. It would also be the first data rewrite outside the ingest path, and the spec says the service does
not update rows. The existing operator path already does the job: `POST /v1/data-sync/backfill` with
`includeIngested: true` re-parses the blobs, and `ReplacingMergeTree` keeps the latest copy. Under
`sync.request-body-mode=delta` a re-ingest also re-encodes the payload rows. That is the existing re-ingest
behaviour, but the upgrade note says so. Days whose blobs are gone keep `""`.

### D6. The catalog description is corrected with a guarded `UPDATE`

`V64__event_kind_description.sql` sets the new text `WHERE` the description still equals the `V6` text, following
`V62__budget_outcome_description.sql`. It has a one-line header that links the owning spec.

## Risks / Trade-offs

- **`llm_call` totals rise at the deploy.** A dashboard trend of LLM calls, tokens or cache hit rate jumps on the
  deploy day, or on the first backfilled day. → The upgrade note calls it out, and a backfill over the dashboard
  window removes the step.
- **Core adds or renames a native path.** The new path lands in `""` until it is copied in. → D2 keeps one copy to
  update. The failure mode is under-counting, which is visible, never a wrong label.
- **Substring quirks stay.** The quirks in D1 remain. → The spec states them explicitly, so a consumer can see
  which rows they affect.
- **A backfill of a long range is heavy.** It re-reads every blob and rewrites the payload table. → It is optional.
  The note recommends limiting it to the window the dashboards read.

## Migration Plan

1. Before the deploy, check the volume of any `llm` pipeline that filters on `event_kind = 'llm_call'`: it starts
   making model calls for the newly classified rows. Then deploy. New records classify under the new rules. The
   catalog migration updates the description.
2. Optional: backfill the days to reclassify with `includeIngested: true`. A day reclassifies only once its merged
   parts collapse, or immediately for reads that use `FINAL`.
3. Rollback: the previous build writes `""` for these URIs again. Rows already written keep `llm_call`,
   `count_tokens` or `rate`, which an older build reads as plain strings. The description migration is harmless to
   keep.

## Open Questions

- None blocking. The Core patterns were checked against `RouteTemplate` (`LLM_MESSAGES_API_COUNT_TOKENS`,
  `LLM_MESSAGES_API`, `LLM_RESPONSES_API`, `LLM_RESPONSES_API_UNVERSIONED`, `RATE_RESPONSE`).
