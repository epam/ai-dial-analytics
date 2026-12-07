## 1. Shared Core route table

- [x] 1.1 Move the anchored DIAL Core path patterns out of `sync.inline.ApiClassifier` into one shared class named
      after Core's `RouteTemplate` entries, with a single `match(uri)` that removes the query string. Add
      `RATE_RESPONSE` (`^/+v1/(?<id>.+?)/rate$`).
- [x] 1.2 Re-point `ApiClassifier` at the shared table, mapping `RATE_RESPONSE` to no `Api`. `ApiClassifierTest`
      passes unchanged.

## 2. Event-kind classifier

- [x] 2.1 In `DeriverRegistry.classifyEventKind`, keep the four substring rules as they are, then apply the path
      rules: `LLM_MESSAGES_API_COUNT_TOKENS` → `count_tokens`; `LLM_MESSAGES_API`, `LLM_RESPONSES_API` and
      `LLM_RESPONSES_API_UNVERSIONED` → `llm_call`; `RATE_RESPONSE` → `rate`; otherwise `""`.
- [x] 2.2 Update the deriver's Javadoc list in `DeriverRegistry` to the new kinds.
- [x] 2.3 `DeriverRegistryTest`: one parameterized case per URI in the `data-sync` scenarios, covering each kind,
      with and without query strings. Include the cases that keep a substring rule's kind
      (`/v1/deployments/app-a/route/x/rate` → `route`), the global-route and whole-path cases that stay `""`, and
      the blank and absent URIs.
- [x] 2.4 `MappingEngineTest`: the existing streamed `/anthropic/v1/messages?beta=true` record maps to
      `event_kind` `llm_call`, and a `count_tokens` record maps to `count_tokens`.

## 3. Catalog description

- [x] 3.1 Add `src/main/resources/db/migration/postgres/V64__event_kind_description.sql`. It has a one-line header
      linking `openspec/specs/table-management/spec.md`, and a guarded `UPDATE` of the `dial_usage_log.event_kind`
      description that runs only where the text still equals what `V6` wrote.
- [x] 3.2 Test both scenarios: the seeded text is replaced, and an edited text is kept, following the existing test
      for `V62__budget_outcome_description.sql`.

## 4. Docs and dashboards

- [x] 4.1 `docs/column-mapping.md`: the `classify-event-kind` row lists all six kinds and links the `data-sync`
      spec requirement for the rules.
- [x] 4.2 `docs/release-0.25-upgrade.md` "What else is new": native Anthropic Messages and OpenAI Responses calls are
      `llm_call`, and `count_tokens` and `rate` are new kinds. Explain that `llm_call` totals and cache ratios rise
      from the deploy, and give the optional `includeIngested: true` backfill to reclassify history. Mention its
      cost and that, under delta request-body mode, it re-encodes payload rows.
- [x] 4.3 `grafana/dashboards/adas-agentic-depth.json`: the "LLM calls vs MCP calls over time" description lists the
      current kinds instead of "five values". The "Deepest turns" description's hop list includes `count_tokens`
      and `rate`.
- [x] 4.4 `grafana/dashboards/adas-cost-and-model-mix.json`: check that the deployment × kind panel's description
      of `unlabelled` still holds, and reword it if it names what lands there.
- [x] 4.5 `local_env/seed/seed_dial_usage_log.py`: no change needed unless it seeds native-API URIs. Confirm.

## 5. Spec sync and verification

- [x] 5.1 Confirm that the merged `data-sync` and `table-management` specs match the shipped behaviour. The
      `rate-analytics` spec needs no change because its predicate does not read `event_kind`.
- [x] 5.2 Run `.claude/skills/pr-ready/hygiene-sweep.pl` over the branch. Test fixtures use invented ids and paths.
- [x] 5.3 `./gradlew clean build` passes.
