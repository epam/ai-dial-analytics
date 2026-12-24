# Spec Delta

## MODIFIED Requirements

### Requirement: The governed data plane requires an exact runner contract version

Every request to a runner-only data-plane endpoint SHALL carry the `Adas-Contract-Version` header naming
the contract the caller was built against, and SHALL be refused unless it equals the version this service
serves. The endpoints SHALL be `POST /v1/pipelines/{name}/scan`, `POST /v1/pipelines/{name}/group-rows`
and `POST /v1/pipelines/{name}/rows`, plus `POST /v1/pipelines/{name}/materialize` (see the
`class1-enrichment` capability) and `POST /v1/pipelines/{name}/trial-input` (see "A runner-only trial-input
read serves the runner's dry run"), and `POST /v1/pipelines/{name}/snapshot` and
`POST /v1/pipelines/{name}/snapshot/preview` (see [pull-pipeline](../pull-pipeline/spec.md)). The version this service serves SHALL be `8`, raised from `7` when the
`pull` kind and its two endpoints joined the set: a runner built for `7` would never run a `pull` pipeline, with nothing to
say so, and one built for `8` must not call an ADAS that lacks the endpoints.

The version SHALL be a single opaque integer compared for **equality**, not a range and not an ordering:
the service SHALL NOT attempt to serve a caller that declares any other value. It SHALL be a property of
the build, not configuration — a deployment that could set it to the wrong value could disable every
pipeline at once, silently, which is the failure this requirement exists to remove. It SHALL be raised
whenever a breaking change lands in the compiled projection or in any of these seven endpoints' request or
response shapes.

Refusals SHALL use the shared error contract: a missing header SHALL be HTTP 409
`runner_contract_required` and a header that does not match SHALL be HTTP 409
`runner_contract_mismatch`, whose message SHALL name both the version served and the version declared so
the reader learns which side is behind. The refusal SHALL be decided **before** any pipeline lookup, the
per-call grant check and any query, so a skewed caller cannot consume a read budget or reach ClickHouse.
It SHALL be decided **after** authentication: an unauthenticated caller SHALL still be answered `401`,
because "who is calling" is settled before "which build is calling".

This requirement exists because the transport survives a version skew that the definition does not. A
declaration-shape change can leave these endpoints unchanged, so a runner built against the older
shape keeps calling them successfully while holding a declaration it cannot execute — and the scan
cursor, which advances at enqueue and is never re-examined, runs through the backlog producing nothing.
The requirement is therefore stated over the *transport* rather than over any one missing field: each
shape change removes a different field, and the endpoints stay just as willing.

Refusing the call is what this service can guarantee on its own: the cursor is untouched and nothing is
written, whatever the caller does next, so the skew costs a stall rather than a loss. It is deliberately
*not* the whole of "equivalent to a runner scaled to zero" — a chunk already queued on the caller's side
reaches its model call without asking this service anything, so suppressing the spend is the runner half's
responsibility and is specified there. This requirement covers what is decidable from the request alone.

The operator surfaces `POST /v1/pipelines/{name}/preview` and `/refresh`, pipeline registration, and both
read projections SHALL NOT require the header, so a management client, the OpenAPI console and an
operator's own reads are unaffected by it.

#### Scenario: A scan without the contract header is refused before any lookup

- **WHEN** `POST /v1/pipelines/{name}/scan` is called with no `Adas-Contract-Version` header
- **THEN** the response is HTTP 409 `runner_contract_required`, no scan is executed, and the pipeline's
  cursor position and the caller's read budget are untouched

#### Scenario: A caller declaring a different contract version is refused on every data-plane endpoint

- **WHEN** `scan`, `group-rows`, `materialize`, `rows`, `trial-input`, `snapshot` or `snapshot/preview` is called with an `Adas-Contract-Version` that
  differs from the version served
- **THEN** each response is HTTP 409 `runner_contract_mismatch` with a message naming both versions, and
  no row is read, computed or written

#### Scenario: A matching caller is served exactly as before

- **WHEN** the same requests carry the matching `Adas-Contract-Version`
- **THEN** each endpoint behaves exactly as specified elsewhere in this capability, the header having no
  effect beyond admission

#### Scenario: An operator surface does not require the header

- **WHEN** `POST /v1/pipelines/{name}/preview` or `/refresh` is called with no `Adas-Contract-Version`
  header
- **THEN** the request is served normally, because these are operator surfaces rather than the runner's
