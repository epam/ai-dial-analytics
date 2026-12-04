## ADDED Requirements

### Requirement: The event kind is classified from the request URI

The default `dial_usage_log` mapping SHALL derive `event_kind` from the record's request URI alone, with the
`classify-event-kind` deriver. The deriver SHALL apply the rules below in order, and the first rule that matches
SHALL decide the kind. A URI that matches no rule, and an absent or blank URI, SHALL yield the empty string.

**Substring rules.** These are tested against the whole URI in lower case, so they also see its query string:

| # | The URI contains | `event_kind` |
|---|---|---|
| 1 | `/chat/completions` | `llm_call` |
| 2 | `/embeddings` | `embedding` |
| 3 | `/mcp` | `mcp` |
| 4 | `/route/` | `route` |

That they see the query string is a known quirk, kept so that no stored kind changes:
`/openai/v1/responses?callback=/mcp/x` is `mcp`, not `llm_call`.

**Path rules.** These SHALL be tried only when no substring rule matched. Each one SHALL match the whole path of the
URI, which is the URI with everything from the first `?` removed. They are the paths on which DIAL Core serves each
API. One or more leading `/` SHALL be accepted, and matching SHALL be case-sensitive on the raw path, so
percent-encoding is kept. `{id}` is one or more characters and MAY contain `/`.

| # | The path is | `event_kind` |
|---|---|---|
| 5 | `/anthropic/v1/messages/count_tokens` | `count_tokens` |
| 6 | `/anthropic/v1/messages` | `llm_call` |
| 7 | `/openai/v1/responses`, `/openai/responses` | `llm_call` |
| 8 | `/v1/{id}/rate` | `rate` |

A `count_tokens` call counts tokens but generates nothing and is not priced, so it SHALL NOT be classified as
`llm_call`. The deriver SHALL NOT infer a kind from the request method, the response, the token counts or the route
columns, and SHALL NOT guess a kind from a path's last segments beyond the rules above. A global route with an
operator-chosen path, such as `/claude_code_router/v1/messages`, therefore yields the empty string. The other
Responses endpoints, `/openai/v1/responses/{id}` and `/openai/v1/responses/{id}/cancel`, also yield the empty
string, and so do legacy text completions, `/openai/deployments/{id}/completions`. That deprecated API is outside
these rules, which add the native APIs only; labelling it is a change of its own.

A record whose URI a substring rule matches SHALL keep the kind that rule yields, even when a path rule would also
match it. For example, `/v1/deployments/app/route/x/rate` stays `route`. The path rules therefore change no row
whose `event_kind` was not blank before them.

**History.** The classification applies to a record when it is ingested. Rows ingested earlier keep the kind they
were stored with. The service SHALL NOT rewrite them in place, in a migration or at query time. To reclassify a
range, an operator runs a `data-sync` backfill over it with `includeIngested: true`. The re-ingested rows collapse
onto the stored ones on the table's deduplication key, and the latest copy is kept. Days whose source blobs no longer
exist keep their stored kinds.

The `rate_analytics` emit predicate SHALL NOT read `event_kind`, so these rules do not change which records produce
a rating row. `rate` is therefore not a rating count: the kind follows the path alone, so a `GET` or a failed `POST`
to a rating path is `rate` with no rating row, and a rating whose path contains `/mcp`, such as
`/v1/applications/public/mcp-app__1.0.0/rate`, is `mcp` and does produce one.

#### Scenario: A chat completion is an LLM call

- **WHEN** a record's request URI is `/openai/deployments/gpt-x/chat/completions?api-version=2024-10-21`
- **THEN** the ingested row's `event_kind` is `llm_call`

#### Scenario: An Anthropic Messages call is an LLM call

- **WHEN** a record's request URI is `/anthropic/v1/messages`, or `/anthropic/v1/messages?beta=true`
- **THEN** the ingested row's `event_kind` is `llm_call`

#### Scenario: An OpenAI Responses call is an LLM call

- **WHEN** a record's request URI is `/openai/v1/responses`, `/openai/v1/responses?api-version=2025-01-01-preview`
  or `/openai/responses`
- **THEN** the ingested row's `event_kind` is `llm_call`

#### Scenario: A token-counting call is not an LLM call

- **WHEN** a record's request URI is `/anthropic/v1/messages/count_tokens`, or
  `/anthropic/v1/messages/count_tokens?beta=true`
- **THEN** the ingested row's `event_kind` is `count_tokens`

#### Scenario: A rating call has its own kind

- **WHEN** a record's request URI is `/v1/applications/public/app-a__1.0.0/rate` or `/v1/deployments/model-a/rate`
- **THEN** the ingested row's `event_kind` is `rate`

#### Scenario: An embedding call

- **WHEN** a record's request URI is `/openai/deployments/embed-a/embeddings`
- **THEN** the ingested row's `event_kind` is `embedding`

#### Scenario: An MCP call

- **WHEN** a record's request URI is `/v1/deployments/server-a/mcp` or `/v1/toolset/toolsets/public/set-a__1.0.0/mcp`
- **THEN** the ingested row's `event_kind` is `mcp`

#### Scenario: An application route

- **WHEN** a record's request URI is `/v1/deployments/app-a/route/search`
- **THEN** the ingested row's `event_kind` is `route`

#### Scenario: A substring rule wins over a path rule

- **WHEN** a record's request URI is `/v1/deployments/app-a/route/x/rate`
- **THEN** the ingested row's `event_kind` is `route`, not `rate`

#### Scenario: A substring rule matches anywhere in the URI

- **WHEN** a record's request URI is `/v1/deployments/app-a/route/x/chat/completions`, or
  `/v1/applications/public/mcp-app__1.0.0/rate`
- **THEN** the ingested row's `event_kind` is `llm_call` for the first and `mcp` for the second, because the
  substring rules run first and do not match whole path segments

#### Scenario: A global route is not classified by its path's look

- **WHEN** a record's request URI is `/claude_code_router/v1/messages?beta=true` or
  `/claude_code_router/v1/messages/count_tokens`
- **THEN** the ingested row's `event_kind` is the empty string

#### Scenario: A path rule matches the whole path only

- **WHEN** a record's request URI is `/openai/v1/responses/resp_1`, `/openai/v1/responses/resp_1/cancel`,
  `/anthropic/v1/messages/extra` or `/ANTHROPIC/v1/messages`
- **THEN** the ingested row's `event_kind` is the empty string

#### Scenario: A path rule accepts repeated leading slashes and keeps percent-encoding

- **WHEN** a record's request URI is `//anthropic/v1/messages`, or `/v1/applications/public/app%20a__1.0.0/rate`
- **THEN** the ingested row's `event_kind` is `llm_call` for the first and `rate` for the second

#### Scenario: A substring rule sees the query string

- **WHEN** a record's request URI is `/openai/v1/responses?callback=/mcp/x`
- **THEN** the ingested row's `event_kind` is `mcp`, not `llm_call`

#### Scenario: A legacy text completion is not classified

- **WHEN** a record's request URI is `/openai/deployments/gpt-x/completions`
- **THEN** the ingested row's `event_kind` is the empty string

#### Scenario: An unrecognized or absent URI

- **WHEN** a record's request URI is `/v1/health`, is blank, or is absent
- **THEN** the ingested row's `event_kind` is the empty string

#### Scenario: Stored rows keep their kind until re-ingested

- **WHEN** rows of Anthropic Messages calls were ingested with an empty `event_kind` before the path rules existed
- **THEN** they read the empty string until their blobs are re-ingested, and after a backfill of their days with
  `includeIngested: true` they read `llm_call`

#### Scenario: A rating row does not depend on the kind

- **WHEN** a successful `POST` to `/v1/applications/public/app-a__1.0.0/rate` is ingested
- **THEN** it produces a `rate_analytics` row exactly as before, and its `dial_usage_log` row's `event_kind` is
  `rate`
