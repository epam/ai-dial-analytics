# authentication Specification

## Purpose

Gate access to the service's functional endpoints behind a configurable security mode. When enabled
(`oidc`), the service authenticates callers via Bearer tokens — JWTs validated against any of several
configured identity providers, or opaque tokens introspected via a provider userinfo endpoint — maps
provider roles onto the application roles `FULL_ADMIN` and `READ_ONLY_ADMIN`, and enforces that
mutating endpoints require `FULL_ADMIN`. A DIAL API key is a second credential source, presented in the
`Api-Key` header on either surface and — on the Flight SQL surface only, for clients that can express
nothing else — as `Basic` credentials under a fixed sentinel username. Operational and documentation
paths stay public, and all
authentication/authorization failures surface through the standard `ErrorView` contract. When disabled
(`none`, the default), all endpoints are open and authorization is not enforced.
## Requirements
### Requirement: Security mode selection

The service SHALL support a configurable security mode via the `security.mode` property with two
values: `oidc` and `none`. The default SHALL be `none`. When the mode is `none`, all endpoints are
accessible without authentication and method-level authorization is not enforced. When the mode is
`oidc`, the service SHALL enforce Bearer-JWT authentication and privilege-based authorization as
specified below.

The mode SHALL be **resolved once**, from a single component, and every authorization decision —
the HTTP filter chain, method-level checks, the Flight authenticator, API-key authentication, the
per-table grant evaluator, the read-column filter, the row-policy filter, saved-query ownership
and rule authorization — SHALL consult that one resolution. No component SHALL re-derive the mode from
the raw property.

A `security.mode` value that is neither `oidc` nor `none` SHALL **fail startup** with an error
naming the offending value. Matching SHALL be case-insensitive, so `OIDC` selects `oidc` rather
than leaving a partially-secured service in which one surface enforces authentication and another
does not.

#### Scenario: Default mode is none
- **WHEN** the service starts with no `security.mode` configured
- **THEN** the mode is `none` and all `/v1/**` endpoints respond without requiring a token

#### Scenario: OIDC mode requires configuration
- **WHEN** the service starts with `security.mode=oidc` and no valid identity provider configured
- **THEN** startup fails fast with an error indicating no identity providers are configured

#### Scenario: An unknown mode fails startup
- **WHEN** the service starts with `security.mode=disabled`
- **THEN** startup fails with an error naming the value, and the service does not begin serving

#### Scenario: Mode matching is case-insensitive
- **WHEN** the service starts with `security.mode=OIDC`
- **THEN** the service enforces `oidc` on every surface, including the Flight port, API-key
  authentication and row-policy enforcement

### Requirement: Bearer JWT authentication

In `oidc` mode the service SHALL authenticate callers using a `Bearer` JWT presented in the
`Authorization` header. The service SHALL reject requests to protected endpoints that present no
token, a malformed token, or a token failing validation.

#### Scenario: Missing token is rejected
- **WHEN** a request to a protected `/v1/**` endpoint is made without an `Authorization` header
- **THEN** the service responds `401` with the `ErrorView` body and error code `unauthorized`

#### Scenario: Malformed token is rejected
- **WHEN** a request presents an `Authorization: Bearer <value>` header whose value is not a valid JWT
- **THEN** the service responds `401` with the `ErrorView` body

### Requirement: Multi-issuer token validation

In `oidc` mode the service SHALL accept JWTs issued by any of several configured identity providers.
Each provider is configured with at least an issuer, a JWKS URI, accepted audiences, and role
claims. The service SHALL select the verification key set by the token's `iss` claim and SHALL
validate the token's signature, issuer, audience, and expiry. A token whose issuer is not configured,
whose audience is not accepted, or which has expired SHALL be rejected.

#### Scenario: Token from a configured issuer is accepted
- **WHEN** a request presents a valid, unexpired JWT whose `iss` matches a configured provider and
  whose audience is accepted
- **THEN** the service authenticates the caller and processes the request

#### Scenario: Unknown issuer is rejected
- **WHEN** a request presents a JWT whose `iss` claim matches no configured provider
- **THEN** the service responds `401` with the `ErrorView` body

#### Scenario: Wrong audience is rejected
- **WHEN** a request presents a JWT whose audience is not in the provider's accepted audiences
- **THEN** the service responds `401` with the `ErrorView` body

#### Scenario: Expired token is rejected
- **WHEN** a request presents a JWT whose expiry is in the past
- **THEN** the service responds `401` with the `ErrorView` body

### Requirement: Opaque token introspection

In `oidc` mode the service SHALL also accept opaque (non-JWT) bearer tokens for providers configured
with a userinfo endpoint. The service SHALL determine per request whether a token is a JWT or opaque,
and for an opaque token SHALL introspect it by calling a configured provider's userinfo endpoint with
the token; the returned claims supply the principal, email, and provider roles, which are mapped onto
privileges as for JWTs. A token that no configured provider can introspect SHALL be rejected.

#### Scenario: Valid opaque token is accepted
- **WHEN** a request presents an opaque bearer token that a configured provider's userinfo endpoint
  accepts and returns claims for
- **THEN** the service authenticates the caller using the userinfo claims and processes the request

#### Scenario: Unintrospectable opaque token is rejected
- **WHEN** a request presents an opaque bearer token that no configured provider's userinfo endpoint accepts
- **THEN** the service responds `401` with the `ErrorView` body

### Requirement: Custom role derivation for opaque providers

For opaque providers the service SHALL support selecting a named role converter instead of claim
paths, because some providers return no role information from their userinfo endpoint and roles have
to be derived from another source. When a provider's role-claims consist of exactly one entry prefixed
`fn:`, the service SHALL derive the caller's provider role names by invoking the named converter with
the caller's token and userinfo claims, rather than by reading claim paths. The derived role names
SHALL then be mapped onto privileges by the provider's (or the default) roles mapping, exactly
as claim-derived role names are.

The service SHALL provide the converter `fn:getGoogleWorkspaceGroups`, which resolves the caller's
direct Google Workspace group memberships and returns each group's id as a provider role name. It
requires the caller's email to be resolvable from the provider's email claims.

A provider naming a converter that does not exist SHALL fail startup.

#### Scenario: Google Workspace groups become provider roles
- **WHEN** an opaque provider sets its role-claims to `fn:getGoogleWorkspaceGroups` and a caller's token
  is introspected successfully
- **THEN** the caller's direct Google Workspace group ids are granted as provider role names and mapped
  onto privileges through the roles mapping

#### Scenario: Missing email fails the custom converter
- **WHEN** a provider selects `fn:getGoogleWorkspaceGroups` and the userinfo response carries none of the
  provider's email claims
- **THEN** the introspection fails and the request is rejected with `401` and the `ErrorView` body

#### Scenario: Unknown converter name fails startup
- **WHEN** the service starts in `oidc` mode with a provider whose role-claims name a `fn:` converter that
  is not registered
- **THEN** startup fails fast with an error naming the unknown converter

### Requirement: Sensitive column authorization

A catalog column MAY be marked `sensitive`. The flag SHALL be a **classification**, not a clearance: no
privilege SHALL act on the table verbs as a clearance for sensitive columns, and there SHALL be no
`TABLE_SENSITIVE` privilege. A user query SHALL reach a column only when the caller holds `TABLE_READ` on the
table that owns the column **and** the caller's effective read-column policy on that table admits the column
(see [table-access-control](../table-access-control/spec.md), "Per-role column policies"). A policy is
`{"selector": "all"}`, which admits every column, sensitive ones included; `{"selector": "non_sensitive"}`, which
admits the columns not classified sensitive when the request is resolved; or an explicit list of column names, which
admits exactly the columns it names, sensitive ones included. `TABLE_READ` SHALL be resolved as the union of what
the caller holds globally and what that table grants it, and each role's policy as its mapped selector unless that
role's entry on the table carries `columns`, which replaces it; so a global read paired with a per-table `columns`
entry on the same role qualifies, and so does a per-table `read` grant, whose entry states its columns. For a column
of an enrichment, `TABLE_READ` and the read-column policy SHALL be resolved on the enrichment's source, `TABLE_GET`
on the source or by implication from `modify` held on the enrichment, and `TABLE_MODIFY` on the enrichment itself
(see `table-access-control`, "An enrichment's read-side access is its source's").

The classification SHALL bear on the three table verbs as follows:

- `TABLE_READ`: sensitive **values** SHALL be readable only through a read-column policy that admits the
  column, `all` or a list naming it; `non_sensitive` SHALL omit the column for as long as it is classified sensitive.
- `TABLE_GET`: sensitive columns SHALL appear in the catalog read surface (`GET /v1/tables`,
  `GET /v1/tables/{name}`) for every caller who may get the table, carrying `sensitive: true`. Read-column
  policies SHALL NOT filter that surface.
- `TABLE_MODIFY`: sensitive columns SHALL be changeable, and any column's `sensitive` flag
  declarable or changeable, by `TABLE_MODIFY` alone (see **Classification edits require management
  modify**).

Neither the classification nor a read-column policy SHALL narrow `TABLE_WRITE`, a blind insert, or any global-only
privilege.

In `oidc` mode, every column that the caller's effective read-column policy on the owning table excludes SHALL be
filtered out of the resolved query model before it is used. Such columns SHALL therefore be absent from schema
discovery and SHALL NOT be referenceable in any clause of a structured or SQL query
(`select`, `filter`, `group_by`, `having`, `sort`). They SHALL remain present in the catalog read
surface and in the column set a schema mutation resolves against (see `table-management`).
Because an enrichment's read-side access is its source's, the source's policy SHALL govern every enrichment column of
one flattened entity, each judged on its own classification: a caller whose policy on the source is `non_sensitive`
SHALL see none of an enrichment's sensitive columns, and a source list naming one SHALL admit it. How the policies of
a caller's several roles combine is stated in
[table-access-control](../table-access-control/spec.md), "Column visibility by caller role".

A caller whose policy excludes a column SHALL NOT be able to distinguish it from a non-existent
one on the query surface. Referencing it in a query SHALL fail as an
ordinary unknown-field validation error (HTTP 400), each query surface keeping its own validation or diagnostic
response shape. A path that refuses a column instead of hiding it (see `table-access-control`, "Pipeline paths
refuse a hidden column") SHALL refuse an excluded column with HTTP 403 `column_not_entitled` whatever its
classification; there SHALL be no `sensitive_column_not_entitled` code. Visible query schemas SHALL carry each
column's `sensitive` flag for informational use.

Hiding a column is a **working view, not a secrecy guarantee for its name**. The audit trail, the
registry surfaces, the catalog read surface, a table's structural fields (`ordering_key`, `partition_by`,
`grain_key`), and a name collision on a schema `add` or `rename` MAY still name a hidden column. Only its values,
and its presence in the discovery and query views, SHALL be withheld.

When security is disabled (`security.mode=none`) the filter SHALL fail open: all columns, including
sensitive ones, SHALL be visible. The filter SHALL be applied at a single chokepoint in the
catalog-backed query model, so it SHALL cover the query entity list, schema discovery, `POST /v1/queries/execute`,
`POST /v1/queries/execute-sql`, both CSV exports, the translation endpoints, SQL validation, the Flight SQL surface
(its metadata as well as its data) and the empty-projection ("select all") expansion uniformly. The catalog read
surface and the schema mutation surface SHALL NOT apply it.

#### Scenario: Non-admin cannot see or reference a sensitive column

- **WHEN** a caller holding `TABLE_READ` whose effective read-column policy is `{"selector": "non_sensitive"}`
  requests schema discovery for an entity that has a sensitive column, and separately submits a query that
  references that column
- **THEN** the sensitive column is absent from the discovery response, and the query is rejected with
  HTTP 400 as an unknown field — the response does not reveal that the column exists

#### Scenario: The catalog read surface still names the column

- **WHEN** a caller holding `TABLE_GET` on the owning table reads that table's
  definition through `GET /v1/tables/{name}`
- **THEN** the sensitive column is present in the returned column inventory with `sensitive: true`
- **AND WHEN** a caller holding `TABLE_GET` and `TABLE_READ` on the table, whose effective read-column policy there
  is `{"selector": "non_sensitive"}`, reads the same definition
- **THEN** the sensitive column is present in the returned column inventory as well, because no read-column policy
  filters the catalog read surface

#### Scenario: FULL_ADMIN sees and can reference a sensitive column

- **WHEN** a caller holding `TABLE_READ` through a role mapped to `FULL_ADMIN`, whose `all` selector no entry of
  that role on the owning table replaces, requests schema discovery and queries a sensitive column
- **THEN** the sensitive column appears in the discovery response and the query resolves and executes
  normally

#### Scenario: A column policy alone confers nothing

- **WHEN** a caller's only role has an entry on a table carrying no privilege and `columns`
  `{"selector": "all"}`, and the caller holds no verb on the table, globally or by grant
- **THEN** the table is absent from the caller's catalog listing and discovery, and a query naming it
  fails as though the table did not exist

#### Scenario: A global verb and a per-table column policy combine

- **WHEN** a caller holds `TABLE_READ` globally through a role whose mapped selector is `non_sensitive`, and that
  role's entry on one table carries `columns` `{"selector": "all"}`
- **THEN** it reads that table's sensitive values, and every other table's sensitive columns stay
  hidden from it

#### Scenario: The privilege is evaluated per owning table

- **GIVEN** a source and one of its enrichments that both carry sensitive columns
- **WHEN** a caller holding `TABLE_READ` on the source, whose policy there is `{"selector": "all"}`, queries the
  flattened entity
- **THEN** both the source's and the enrichment's sensitive columns resolve
- **AND WHEN** a caller holding `TABLE_READ` on the source, whose policy there is `{"selector": "non_sensitive"}`,
  queries it
- **THEN** neither table's sensitive columns resolve
- **AND WHEN** that caller's role is instead given a source list naming one sensitive enrichment column
- **THEN** that column resolves with no clearance, and every column the list does not name stays hidden

#### Scenario: Security disabled shows sensitive columns

- **WHEN** `security.mode=none` and a caller requests schema discovery or queries a sensitive column
- **THEN** the sensitive column is visible in discovery and resolvable in queries (the filter fails
  open when authentication is not enforced)

#### Scenario: Declassifying a column widens selector reads on the next request

- **GIVEN** role `A` reads a table through `{"selector": "non_sensitive"}`, and the table's column `comment` is
  classified sensitive
- **WHEN** a caller holding `TABLE_MODIFY` on the table clears `sensitive` on `comment`
- **THEN** the next request by a caller carrying `A` discovers and resolves `comment`, with no change to `A`'s entry

#### Scenario: An excluded sensitive column is refused as not entitled

- **WHEN** a caller whose effective policy on a source is `{"selector": "non_sensitive"}` previews a pipeline whose
  declaration reads one of that source's sensitive columns
- **THEN** the response is HTTP 403 `column_not_entitled` naming the column, and no row is read

### Requirement: Public paths

The service SHALL permit access without authentication to the `actuator` health, info, and prometheus endpoints.
The springdoc OpenAPI UI and API-docs paths SHALL be public only when `security.disable-swagger-authorization`
is `true`; otherwise, in `oidc` mode, they SHALL require an authenticated caller and need no privilege. The
document maps every functional endpoint, which is why it is not public by default.

#### Scenario: Health endpoint is public
- **WHEN** a request is made to the actuator health endpoint without a token in `oidc` mode
- **THEN** the service responds `200`

#### Scenario: API description requires a credential by default
- **WHEN** `/v3/api-docs` or the Swagger UI is requested without a credential in `oidc` mode and
  `security.disable-swagger-authorization` is `false`
- **THEN** the service responds `401` with error code `unauthorized`

#### Scenario: Any authenticated caller reads the API description
- **WHEN** `/v3/api-docs` is requested in `oidc` mode with a valid credential, whatever privileges it maps to
- **THEN** the service responds `200` with the OpenAPI document

#### Scenario: Swagger authorization disabled
- **WHEN** `security.disable-swagger-authorization` is `true` in `oidc` mode
- **THEN** `/v3/api-docs` and the Swagger UI are served without a credential, and `/v1` endpoints still require one

### Requirement: Auth failures use the ErrorView contract

Authentication and authorization failures SHALL return the standard `ErrorView` JSON shape
(`{status, error, message, path, method}`). A `401` response SHALL use error code `unauthorized` and
a `403` response SHALL use error code `forbidden`.

#### Scenario: 401 body shape
- **WHEN** an unauthenticated request to a protected endpoint is rejected
- **THEN** the response body is an `ErrorView` with `status` 401 and `error` `unauthorized`

#### Scenario: 403 body shape
- **WHEN** an authenticated but insufficiently-privileged request is rejected
- **THEN** the response body is an `ErrorView` with `status` 403 and `error` `forbidden`

### Requirement: API-key authentication

In `oidc` mode, when `security.api-key.enabled` is `true`, the service SHALL additionally accept an
API key presented in the `Api-Key` request header. The service SHALL validate the key by
introspecting it against DIAL Core's `/v1/user/info` endpoint (base URL from
`security.api-key.core-url`), map the roles Core returns onto privileges through the same
`roles-mapping` parse a Bearer caller uses, and authorize the request under the same per-endpoint
privilege rules. An API-key caller whose Core roles map to **no** privilege SHALL be authenticated and
SHALL carry its raw Core role names, so a per-table grant naming one of them authorizes it — a
deployment whose keys are authorized entirely by grants is legitimate, and startup SHALL NOT require any
mapping to yield a privilege. When `security.api-key.enabled` is `false` (the default), the `Api-Key` header
SHALL be ignored. API-key authentication SHALL NOT be active in `none` mode.

#### Scenario: Valid project-key with a mapped role is authenticated
- **WHEN** a request to a protected `/v1/**` endpoint presents an `Api-Key` header whose Core
  introspection returns a `project` and a role that maps to a privilege
- **THEN** the service authenticates the caller and processes the request under that privilege

#### Scenario: API-key auth ignored when disabled
- **WHEN** `security.api-key.enabled` is `false` and a request presents only an `Api-Key` header
- **THEN** the header is not used for authentication and the request is treated as unauthenticated
  (rejected `401` on protected endpoints)

### Requirement: API-key key shapes

The service SHALL support the two response shapes DIAL Core returns from `/v1/user/info`. When the
response contains a non-blank `project`, the caller is a project-key caller and the returned roles
SHALL be mapped using `security.api-key.roles-mapping`. When the response contains `userClaims`, the
caller is a JWT-rooted per-request key; the principal and email SHALL be read from the claims named
by `security.defaults.principal-claim` and `security.defaults.email-claim`, and the returned roles
SHALL be mapped using `security.defaults.roles-mapping`. A response containing neither `project` nor
`userClaims`, or a `userClaims` response missing the configured principal claim, SHALL be rejected.

#### Scenario: Project-key roles use the api-key mapping
- **WHEN** Core returns `{"project":"acme","roles":["admin"]}` and
  `security.api-key.roles-mapping` maps `admin` to `FULL_ADMIN`
- **THEN** the caller is granted every privilege the `FULL_ADMIN` bundle expands to, and its raw Core
  role `admin` alongside them; no authority named after the bundle is ever granted

#### Scenario: JWT-rooted key roles use the defaults mapping
- **WHEN** Core returns a `userClaims` object carrying the configured principal claim and a role
  that `security.defaults.roles-mapping` maps to a privilege
- **THEN** the caller is authenticated with that privilege and the principal/email taken from the
  configured claims

#### Scenario: Malformed Core response is rejected
- **WHEN** Core returns a body containing neither `project` nor `userClaims`
- **THEN** the service responds `401` with the `ErrorView` body and error code `unauthorized`

### Requirement: API-key credential envelopes on the Flight surface

In `oidc` mode, when `security.api-key.enabled` is `true`, the Flight SQL surface SHALL accept a DIAL API
key in two additional envelopes beyond the `Api-Key` header:

- `authorization: Basic base64(<username>:<password>)`, where `<username>` SHALL be the fixed sentinel
  `api-key` (compared case-insensitively) and `<password>` SHALL be the API key. This exists for clients
  that can express only a username and a password and can set neither a custom header nor a bearer token.
- `authorization: Bearer adas-api-key:<key>`, a marked bearer value whose marker `adas-api-key:` SHALL be
  stripped before validation.

Both envelopes SHALL resolve to the **same** validation path as the `Api-Key` header — introspection
against DIAL Core's `/v1/user/info`, the same SHA-256-keyed introspection cache, the same mapping onto privileges — and SHALL produce, **on the Flight surface**, an authenticated
caller indistinguishable from one that presented the same key in an `Api-Key` header on that surface:
same principal, same email, same authorities, and the same read-column selector for each provider role. A caller
in either envelope SHALL be authorized under the
same rules as any other Flight caller. Neither envelope SHALL be accepted when
`security.api-key.enabled` is `false`, and neither SHALL be active in `none` mode.

The equivalence is stated here for the Flight surface, where the envelopes are accepted. That the same key yields
the same identity over HTTP as over Flight — the same privileges, raw provider roles, role read-column selectors and
caller values — is stated in "Uniform caller identity across authentication entry points".

These envelopes SHALL be confined to the Flight SQL surface. HTTP `/v1/**` SHALL continue to accept only
a `Bearer` token or an `Api-Key` header, and SHALL NOT accept a `Basic` credential.

The service SHALL NOT issue a credential of its own in exchange for either envelope. In particular the
value returned when a Flight `Basic` credential is accepted SHALL carry the presented API key unchanged,
SHALL have no independent lifetime, and SHALL NOT be recorded server-side — so that every call is
validated afresh and a revoked key ceases to work within the same
`security.api-key.cache-ttl-seconds` bound that governs the `Api-Key` header, with no session credential
able to outlive it.

A `Basic` credential whose username is not the sentinel SHALL be rejected with a message naming the
accepted username, and its password SHALL NOT be introspected. It SHALL NOT be ignored in favour of the
password alone: the authenticated principal comes from introspecting the key, so a caller who supplied a
different username must not be authenticated as the key's principal while believing they authenticated as
the identity they typed.

#### Scenario: Sentinel Basic credential authenticates as the key's principal
- **WHEN** a Flight call presents `authorization: Basic base64("api-key:<key>")` and Core introspection
  resolves that key to a principal with a mapped role
- **THEN** the caller is authenticated as that principal with that role, exactly as if the key had been
  presented in an `Api-Key` header

#### Scenario: Sentinel username is matched case-insensitively
- **WHEN** the username in the `Basic` credential is `API-KEY` or `Api-Key`
- **THEN** it is accepted as the sentinel

#### Scenario: Non-sentinel username is rejected without introspection
- **WHEN** a Flight call presents `authorization: Basic base64("someone@example.com:<valid key>")`
- **THEN** the call is rejected with a message naming `api-key` as the accepted username, DIAL Core is not
  called, and no caller is authenticated

#### Scenario: Marked bearer envelope is equivalent to the header
- **WHEN** a Flight call presents `authorization: Bearer adas-api-key:<key>`
- **THEN** the marker is stripped and the key is validated by the same introspection path and cache as the
  `Api-Key` header, yielding the same principal and authorities

#### Scenario: Envelopes share the introspection cache
- **WHEN** the same key is presented within the cache TTL in an `Api-Key` header, in a `Basic` credential,
  and in the marked bearer envelope
- **THEN** DIAL Core `/v1/user/info` is called at most once across those calls

#### Scenario: Revocation is not outlived
- **WHEN** a caller has authenticated with the `Basic` envelope and the key subsequently stops
  introspecting successfully
- **THEN** calls made after the cached introspection expires are rejected, because no server-issued
  credential exists that could keep the caller authenticated

#### Scenario: Basic is not accepted over HTTP
- **WHEN** a request to a protected `/v1/**` endpoint presents only `Authorization: Basic base64("api-key:<valid key>")`
- **THEN** the request is treated as unauthenticated and rejected `401` with the `ErrorView` body

#### Scenario: Envelopes are inert when API-key auth is disabled
- **WHEN** `security.api-key.enabled` is `false` and a Flight call presents the `Basic` envelope with an
  otherwise valid key
- **THEN** the call is rejected as unauthenticated

#### Scenario: An envelope carries the key's role selectors
- **WHEN** a Flight call presents the `Basic` envelope with a key whose Core role is mapped to
  `READ_ONLY_SENSITIVE_ANALYTIC`, and the same key is presented in an `Api-Key` header
- **THEN** both calls resolve the `all` selector for that role and discover the same columns, sensitive ones included

### Requirement: Bearer header precedence over API key

When a request carries an `Authorization` header **whose value is `Bearer `-prefixed**, the service SHALL
authenticate it via the Bearer token path and SHALL ignore any `Api-Key` header on that request. An
`Authorization` value carrying any other scheme SHALL NOT be treated as a bearer token.

On HTTP, the presence of an `Authorization` header of **any** scheme SHALL cause the `Api-Key` header to be
ignored: the API-key filter defers to the bearer path on any non-blank `Authorization` value, so a request
combining a non-Bearer `Authorization` value with an otherwise valid `Api-Key` header SHALL be rejected
`401` rather than authenticated by the key.

On the Flight surface, where a `Basic` value is an accepted API-key envelope, credential precedence SHALL
be `Bearer` → `Api-Key` header → `Basic`, so a call is authenticated by the first form present in that
order and no later form is introspected. Precedence there SHALL be decided by the credential's scheme
rather than by the order values arrived in, since a gRPC call may carry the `authorization` header more
than once.

#### Scenario: JWT wins when both headers are present
- **WHEN** a request presents both an `Authorization: Bearer <jwt>` header and an `Api-Key` header
- **THEN** the service authenticates using the JWT and does not introspect the API key

#### Scenario: A non-Bearer Authorization header still suppresses the Api-Key header over HTTP
- **WHEN** a request to a protected `/v1/**` endpoint presents `Authorization: Basic base64("api-key:<valid key>")`
  together with a valid `Api-Key` header
- **THEN** the service responds `401` with the `ErrorView` body — the `Authorization` header suppresses the
  `Api-Key` header, and `Basic` is not an accepted HTTP credential form

#### Scenario: Bearer wins over Basic
- **WHEN** a Flight call presents both `Authorization: Bearer <valid token>` and a `Basic` API-key envelope
- **THEN** the service authenticates using the bearer token and does not introspect the key in the `Basic`
  envelope

#### Scenario: Bearer wins over Basic whatever the wire order
- **WHEN** a Flight call carries the `authorization` header twice, once with a `Bearer` token and once with
  a `Basic` API-key envelope, in either order
- **THEN** the bearer token authenticates the call and the key is not introspected

#### Scenario: Api-Key header wins over a Basic envelope
- **WHEN** a Flight call presents both an `Api-Key` header and a `Basic` API-key envelope
- **THEN** the service authenticates using the `Api-Key` header

### Requirement: API-key failure modes

The service SHALL deny any request whose `Api-Key` is rejected by Core, yields a malformed
introspection response, or maps to no application authority. A key that is rejected or malformed
SHALL produce `401` with error code `unauthorized`; a key that authenticates but maps to no
application authority SHALL be denied `403` by the URL/method rules. When DIAL Core is unreachable or
times out, the service SHALL respond `503` with error code `service_unavailable`. All such responses
SHALL use the standard `ErrorView` contract.

#### Scenario: Invalid API key is rejected
- **WHEN** Core rejects the presented `Api-Key`
- **THEN** the service responds `401` with the `ErrorView` body and error code `unauthorized`

#### Scenario: Unmapped role is forbidden
- **WHEN** an `Api-Key` authenticates but none of its Core roles map to a privilege, and it requests an
  endpoint requiring a global privilege
- **THEN** the request is denied `403` with the `ErrorView` body
- **AND WHEN** the same caller requests a table its raw Core role is granted `read` on
- **THEN** the request succeeds; mapping to no privilege denies nothing a grant authorizes

#### Scenario: Core unavailable yields 503
- **WHEN** the introspection call to DIAL Core fails to connect or times out
- **THEN** the service responds `503` with the `ErrorView` body and error code `service_unavailable`

### Requirement: API-key introspection caching

The service SHALL cache successful API-key introspection results in an in-memory cache keyed by a
SHA-256 digest of the API key, bounded by `security.api-key.cache-ttl-seconds` and
`security.api-key.cache-max-size`. Rejected keys SHALL NOT be cached, so an invalid key is
re-checked against Core on every request. Within the TTL, repeated requests with the same valid key
SHALL be served from the cache without an additional Core call.

#### Scenario: Repeated valid key is served from cache
- **WHEN** the same valid `Api-Key` is presented on several requests within the cache TTL
- **THEN** DIAL Core `/v1/user/info` is called at most once for those requests

#### Scenario: Invalid key is not cached
- **WHEN** an invalid `Api-Key` is presented on several requests
- **THEN** each request results in a fresh Core introspection call

### Requirement: Application privileges and bundles

The service SHALL define a closed set of **application privileges** as the unit of authorization,
each named `<OBJECT>_<VERB>` over the object classes `TABLE`, `REGISTRY`, `AUDIT`, `SAVED_QUERY`,
`DATA_SYNC` and `SETTINGS`: `TABLE_GET`, `TABLE_READ`, `TABLE_WRITE`,
`TABLE_MODIFY`, `TABLE_CREATE`, `TABLE_DELETE`, `TABLE_GRANT`, `REGISTRY_READ`, `REGISTRY_ADMIN`,
`AUDIT_READ`, `DATA_SYNC_OPERATE`, `SAVED_QUERY_READ`, `SAVED_QUERY_WRITE`,
`SAVED_QUERY_PUBLISH`, `SETTINGS_READ` and `SETTINGS_WRITE`. `SETTINGS_READ` reads and `SETTINGS_WRITE`
replaces the instance settings (see `instance-settings`). There SHALL be no `TABLE_LIST`, `TABLE_SENSITIVE` or
`TABLE_READ_SENSITIVE` privilege, and no privilege SHALL act as a clearance on sensitive columns (see **Sensitive
column authorization**).

Four of them — `TABLE_GET`, `TABLE_READ`, `TABLE_WRITE` and
`TABLE_MODIFY` — are **table-scoped**: they MAY be held globally, over every table, or checked on a
single table (see `table-access-control`), and a caller's effective access SHALL be the union of the
two. All four SHALL be **grantable** on a single table. The remaining privileges are global-only.
A `TABLE_` prefix SHALL NOT itself imply table scope.

The service SHALL additionally define **bundles** — reserved names that expand to a privilege set and a default
read-column selector:

| Bundle | Privileges | Read columns |
|---|---|---|
| `FULL_ADMIN` | every privilege | `all` |
| `READ_ONLY_ADMIN` | `TABLE_GET`, `TABLE_READ`, `REGISTRY_READ`, `AUDIT_READ`, `SAVED_QUERY_WRITE`, `SETTINGS_READ` | `non_sensitive` |
| `READ_ONLY_ANALYTIC` | `TABLE_READ`, `SAVED_QUERY_WRITE`, `SETTINGS_READ` | `non_sensitive` |
| `READ_ONLY_SENSITIVE_ANALYTIC` | `TABLE_READ`, `SAVED_QUERY_WRITE`, `SETTINGS_READ` | `all` |

A bundle SHALL be expanded when configuration is parsed, and SHALL NOT be observable by any
authorization check thereafter: no endpoint, filter or evaluator SHALL branch on a bundle name.
Its selector SHALL be kept with the provider role the bundle is mapped to, as that role's default read-column
policy (see `table-access-control`, "Per-role column policies"), and SHALL NOT be granted as an authority.
`FULL_ADMIN` and `READ_ONLY_ADMIN` SHALL expand to exactly the authority the corresponding
application role carries today, with **declared exceptions**. First, reading a table's access entries
(`GET /v1/tables/{name}/access` and `GET /v1/tables/{name}/access?role=<role>`) requires `TABLE_GRANT`, which
`READ_ONLY_ADMIN` does not hold, so a caller that could read a table's access under that bundle receives `403`. The
entries disclose which provider roles exist and what each may do, which is not a catalog read (see
`table-access-control`). `READ_ONLY_ADMIN` and
`READ_ONLY_ANALYTIC` default to the `non_sensitive` selector, so under them queries omit sensitive
columns, while the catalog read surface, which no read-column policy filters, shows them to `READ_ONLY_ADMIN` (see
`table-management`). A second declared exception narrows `FULL_ADMIN`: it no longer sees
another caller's `personal` saved query anywhere, the saved-query revision endpoint and the activity feed
included (see `saved-queries` and `audit-trail`), and it never sees another caller's `private` dashboard. A third concerns mappings rather
than bundles. A `roles-mapping` that names `SAVED_QUERY_WRITE` or `SAVED_QUERY_PUBLISH` without
`SAVED_QUERY_READ` confers `SAVED_QUERY_READ` by implication, with the reach **Table management and query
privilege implication** states. No other bundle's authority changes. A fourth is additive: `READ_ONLY_ADMIN`, `READ_ONLY_ANALYTIC` and
`READ_ONLY_SENSITIVE_ANALYTIC` gain `SETTINGS_READ`, and `FULL_ADMIN`, being every privilege, gains
`SETTINGS_READ` and `SETTINGS_WRITE`. A `roles-mapping` that names raw privileges rather than a bundle gains
neither, and must name `SETTINGS_READ` for its holders to read the settings. A fifth separates management from query
access: `TABLE_READ` no longer confers `TABLE_GET`, so `READ_ONLY_ANALYTIC`, `READ_ONLY_SENSITIVE_ANALYTIC` and a
`roles-mapping` that names `TABLE_READ` without `TABLE_GET` no longer reach the catalog read surface, while
`READ_ONLY_ADMIN` declares `TABLE_GET` and keeps it. Apart from those five, and the retired tokens below that fail
startup, an unmodified `roles-mapping` changes nothing observable. A table's access entries are keyed by raw provider roles, so a
bundle name SHALL be refused as the role of `PUT /v1/tables/{name}/access?role=<role>` (`422 validation_error`). An entry
stored under a bundle name by an earlier build, which matches a raw provider role of that name, SHALL keep applying as
stored until it is removed with `DELETE /v1/tables/{name}/access?role=<role>` (see `table-access-control`, "Role-keyed
access API").

Every `roles-mapping` (`security.defaults.roles-mapping`, `providers.<name>.roles-mapping`,
`security.api-key.roles-mapping`) SHALL accept bundle names and privilege names in the same list.
A token that is neither SHALL **fail startup** with an error naming the offending value and the
property that carried it; it SHALL NOT be silently dropped. `TABLE_READ_SENSITIVE`, `TABLE_LIST` and
`TABLE_SENSITIVE` are such tokens: there SHALL be no alias for any of them, and the error for `TABLE_SENSITIVE` SHALL
name a selector as its replacement.

A `roles-mapping` value MAY instead be an object, `{"privileges": [...], "columns": {"selector": "all"}}`, whose
`privileges` list takes the same tokens as the list form and whose optional `columns` SHALL be
`{"selector": "all"}` or `{"selector": "non_sensitive"}`. `columns` is a selector only: a column list, an unknown
selector, an unknown member or a malformed value SHALL fail startup with an error naming the property and the role.
A list of column names belongs on a table's access entry (see `table-access-control`, "Per-role column policies"),
since a mapping is not validated against the catalog and would not follow a rename or drop.

A provider role whose mapping confers no `TABLE_READ` SHALL carry no default read-column selector, whatever `columns`
the mapping states: such a role may still govern a read that another mapping credits to its name (see
`table-access-control`, "Column visibility by caller role"), and a selector kept from a mapping that grants no read
would widen that read. For a role whose mapping confers `TABLE_READ`, the default read-column selector SHALL be, in
order: its mapping's `columns` when present; otherwise the union of the selectors of the bundles it names, `all`
winning over `non_sensitive` whatever their order; otherwise `non_sensitive`. A selector SHALL grant no privilege and
SHALL NOT on its own confer any read. Where a role is named both in `security.defaults.roles-mapping` and in a provider's own
`roles-mapping`, the provider's entry SHALL replace the default entry whole, selector included.

A bundle's declared set SHALL be **stored minimally and closed under implication** when it is
expanded, so the table above lists what each bundle declares rather than everything it confers:
`READ_ONLY_ANALYTIC` declares `TABLE_READ`, `SAVED_QUERY_WRITE` and `SETTINGS_READ`, and thereby also
confers `SAVED_QUERY_READ`. Storing the closure instead would duplicate the
implication edges in four places and let a bundle drift out of step with them.

#### Scenario: A bundle expands to its privileges, closed under implication
- **WHEN** a provider role is mapped to `READ_ONLY_ANALYTIC` and a caller presents a token carrying
  that role
- **THEN** the caller holds `TABLE_READ`, `SAVED_QUERY_WRITE` and `SETTINGS_READ` as declared, plus
  `SAVED_QUERY_READ` by implication, and no other privilege, and the role's default read-column selector
  is `non_sensitive`

#### Scenario: The sensitive analytic bundle reads all columns
- **WHEN** a provider role is mapped to `READ_ONLY_SENSITIVE_ANALYTIC`
- **THEN** its holder holds `TABLE_READ`, `SAVED_QUERY_WRITE` and `SETTINGS_READ` globally, plus `SAVED_QUERY_READ`
  by implication, and neither `TABLE_GET` nor any clearance, and the role's `all` selector reads every table's
  sensitive values where no entry of that role on the table states other columns

#### Scenario: A read of access entries is the one thing READ_ONLY_ADMIN loses
- **WHEN** a caller mapped to `READ_ONLY_ADMIN` reads `GET /v1/tables/{name}/access` or
  `GET /v1/tables/{name}/access?role=<role>`
- **THEN** the response is `403 forbidden`, while every catalog, registry, audit and saved-query read
  that bundle reached before still succeeds

#### Scenario: Only the full administrator bundle writes settings
- **WHEN** callers are mapped, one each, to `FULL_ADMIN`, `READ_ONLY_ADMIN`, `READ_ONLY_ANALYTIC` and
  `READ_ONLY_SENSITIVE_ANALYTIC`
- **THEN** every one of them holds `SETTINGS_READ`, and only the `FULL_ADMIN` caller holds `SETTINGS_WRITE`

#### Scenario: Bundles and privileges mix in one mapping
- **WHEN** a provider role is mapped to `["TABLE_GET", "SAVED_QUERY_READ"]` and another to
  `["FULL_ADMIN"]`
- **THEN** both mappings are accepted and each caller holds exactly the union of what its roles name

#### Scenario: An unknown mapping value fails startup
- **WHEN** a `roles-mapping` value names neither a bundle nor a privilege
- **THEN** startup fails with an error naming the value and the property, and the service does not
  begin serving

#### Scenario: The removed privilege name fails startup
- **WHEN** a `roles-mapping` value names `TABLE_READ_SENSITIVE`
- **THEN** startup fails with an error naming that value and the property that carried it

#### Scenario: A caller with only per-table grants is authenticated
- **WHEN** a valid token maps to no privilege at all
- **THEN** the caller is **authenticated**, holds no global privilege, and MAY still be authorized
  for a specific table by a matching per-table grant

#### Scenario: A read-only administrator reads complete definitions and non-sensitive rows
- **WHEN** a caller mapped to `READ_ONLY_ADMIN` reads `GET /v1/tables/{name}` for a table with a sensitive column,
  and then requests that table's query schema
- **THEN** the definition lists the column with `sensitive: true`, and the query schema omits it

#### Scenario: A mapping states its selector in the object form
- **WHEN** a provider role is mapped to `{"privileges": ["TABLE_READ"], "columns": {"selector": "all"}}` and another
  to `{"privileges": ["TABLE_READ"], "columns": {"selector": "non_sensitive"}}`
- **THEN** both mappings are accepted; the first role reads every column and the second only columns not classified
  sensitive

#### Scenario: A mapped read without a selector reads non-sensitive columns
- **WHEN** a `roles-mapping` value maps a role to `["TABLE_READ"]`, to `["TABLE_READ", "TABLE_GET"]`, or to
  `{"privileges": ["TABLE_READ"]}`
- **THEN** the mapping is accepted and the role's selector is `non_sensitive`

#### Scenario: Bundle selectors on one role combine with all winning
- **WHEN** a role is mapped to `["READ_ONLY_ANALYTIC", "READ_ONLY_SENSITIVE_ANALYTIC"]`, or to the same two bundles
  in the other order
- **THEN** the role's selector is `all` either way

#### Scenario: An object-form selector replaces the bundle selectors
- **WHEN** a role is mapped to `{"privileges": ["FULL_ADMIN"], "columns": {"selector": "non_sensitive"}}`
- **THEN** its holder holds every privilege and the role's selector is `non_sensitive`

#### Scenario: A mapping takes no column list
- **WHEN** a `roles-mapping` value maps a role to `{"privileges": ["TABLE_READ"], "columns": ["project_id", "model"]}`
- **THEN** startup fails with an error naming the property and the role, and the service does not begin serving

#### Scenario: A provider's entry replaces the default entry with its selector
- **GIVEN** `security.defaults.roles-mapping` maps `analysts` to `["READ_ONLY_SENSITIVE_ANALYTIC"]` and a provider's
  own mapping maps `analysts` to `["READ_ONLY_ANALYTIC"]`
- **WHEN** a caller authenticated by that provider carries `analysts`
- **THEN** its default selector is `non_sensitive`

#### Scenario: The retired list privilege fails startup
- **WHEN** a `roles-mapping` value names `TABLE_LIST`
- **THEN** startup fails with an error naming that value and the property that carried it and pointing to `TABLE_GET`

#### Scenario: The retired clearance mapping fails startup
- **WHEN** a `roles-mapping` value names `TABLE_SENSITIVE` or `TABLE_READ_SENSITIVE`
- **THEN** startup fails with an error naming that value and the property that carried it and pointing to a
  selector, and the service does not begin serving

### Requirement: Endpoint authorization by privilege

In `oidc` mode every functional endpoint under `/v1` SHALL require a named privilege, and the URL
layer SHALL NOT grant access on the strength of an application role. The URL layer SHALL require
authentication only; the privilege SHALL be checked per endpoint, and per table where the required
privilege is table-scoped. Any request that reaches no privilege check SHALL be denied.

Table-scoped checks SHALL resolve the table from the request. Where a request resolves several
tables, the caller SHALL hold the required privilege on **every** one of them.

Refusal SHALL preserve non-disclosure: where the missing privilege is `TABLE_GET` or `TABLE_READ` on a table the
caller named, the response SHALL report the table as absent (`404 not_found` for a catalog read, which requires
`TABLE_GET`, and an unknown-entity `400 bad_request` on the query path, which requires `TABLE_READ`) rather than
`403`. Holding the privilege of the other family SHALL NOT change that answer. Where the missing privilege is
global or concerns a write, the response SHALL be `403 forbidden`.

There is one carve-out, and it is not an exception to the rule but a consequence of it. Where the table
is named by a **stored declaration** rather than by the request — the pipeline-scoped data plane, whose
read source comes from the pipeline the caller addressed — refusal SHALL be `403` and MAY name the table
(`pipeline_access_denied`, see `enrichment-runtime`). Reporting that table absent would disclose nothing
the caller does not already have: it addressed a pipeline it is entitled to see, and a pipeline read
already exposes its declaration including the read source's name. The rule protects the caller's
*guesses* about what exists, and there is no guess here.

#### Scenario: A read endpoint requires its privilege rather than an application role
- **WHEN** a caller holding no privilege at all lists saved queries
- **THEN** the service responds `403` with the `ErrorView` body and error code `forbidden`

#### Scenario: A filtered collection answers empty rather than forbidden
- **WHEN** that same caller requests a catalog listing, whose required privilege is table-scoped
- **THEN** the service responds `200` with no entries rather than `403`, because refusing a filtered
  collection would itself disclose that the caller is entitled to nothing (see `table-management`)

#### Scenario: An unreadable table is reported absent, not forbidden
- **WHEN** a caller holding `TABLE_GET` on one table requests the definition of another table it holds no
  `TABLE_GET` on, or a caller holding `TABLE_READ` and no `TABLE_GET` on a table requests that table's definition
- **THEN** the service responds `404 not_found`, and the response does not reveal that the table
  exists

#### Scenario: A multi-table query requires the privilege on every table
- **WHEN** a caller submits a query resolving two tables and holds `TABLE_READ` on only one
- **THEN** the query is rejected as referring to an unknown entity with `400 bad_request`

### Requirement: Authorization coverage is fail-closed

An endpoint that carries no privilege check SHALL be unreachable rather than open, because the URL
layer no longer authorizes by application role. The service SHALL deny any request to a path
that matches no explicit authorization rule, and the build SHALL verify that **every** request
mapping under `/v1` declares exactly one authorization requirement. A request mapping that declares
none, or more than one, SHALL fail the build.

An endpoint that carries no tenant data at all MAY declare that it requires **authentication only**,
which counts as its one requirement. This SHALL be an explicit declaration rather than an absence, so
it is visible in review and an unannotated mapping still fails the build. The only endpoint that
qualifies is `GET /v1/queries/functions`, which describes the query language (see
`query-schema-discovery`).

The declaration SHALL also be checked for coherence: a table-scoped privilege SHALL name the request
parameter carrying the table, or declare that the per-table decision is taken downstream where every
resolved table is in hand; a global-only privilege SHALL do neither.

#### Scenario: An endpoint with no privilege requirement fails the build
- **WHEN** a request mapping under `/v1` is added without a privilege requirement
- **THEN** the build fails, naming the offending handler

#### Scenario: An unmatched path is denied
- **WHEN** a request arrives for a `/v1` path that matches no authorization rule
- **THEN** the service denies it rather than serving it

### Requirement: Uniform caller identity across authentication entry points

Every authentication entry point SHALL construct the caller's authorities identically (Bearer JWT,
opaque-token introspection, DIAL API key over HTTP, and DIAL API key over the Flight surface): the
expanded privilege set **and** the caller's raw provider role names under the reserved prefix.
An entry point SHALL NOT omit the raw provider roles, because per-table grants match on them.

Every entry point SHALL also carry, for each raw provider role, the default read-column selector that the
`roles-mapping` which mapped the credential's roles assigns that role (see "Application privileges and bundles"; for
an API key, "API-key key shapes" names that mapping), because read-column policies are resolved per role. The
selector SHALL travel with its role from that mapping entry. It SHALL NOT be reconstructed from the flat authority
set, which would pair one role's selector with another role's read, and SHALL NOT be borrowed from another
provider's mapping of a role with the same name: a role the caller's own mapping assigns no selector SHALL carry
none.

Every entry point SHALL likewise carry the caller values (see "Caller values derived from the
credential"), because row policies and queries compare rows with them.

Where two entry points share an introspection cache entry for the same credential, the cached
identity SHALL be independent of which surface populated it: the same API key SHALL yield the same
privileges, the same provider roles, the same role selectors and the same caller values whether it is first
presented over HTTP or over Flight.

#### Scenario: An API key yields the same identity on both surfaces
- **WHEN** the same DIAL API key is presented first over the Flight surface and then over HTTP
- **THEN** both requests resolve the same privileges and the same raw provider role names, and a
  per-table grant naming one of those roles authorizes both

#### Scenario: Flight carries provider roles
- **WHEN** a caller authenticates to the Flight surface with an API key whose Core role is listed in
  a table's `read` grant list, and holds no global read privilege
- **THEN** the caller can read that table over Flight

#### Scenario: An API key yields the same caller values on both surfaces
- **WHEN** the same project API key is presented first over the Flight surface and then over HTTP, and
  its role carries the row policy `project_id = caller.project`
- **THEN** both reads return the rows of that key's project

#### Scenario: Every entry point carries the same role selector
- **GIVEN** a provider role `analysts` mapped to `READ_ONLY_SENSITIVE_ANALYTIC` in every mapping that maps the
  credentials below
- **WHEN** a caller carrying `analysts` is authenticated by a Bearer JWT, by an introspected opaque token, by a DIAL
  API key over HTTP and by the same key over Flight, and discovers a table with a sensitive column each time
- **THEN** every request resolves the `all` selector for `analysts` and discovers the same columns, the sensitive one
  included

#### Scenario: A selector stays with the role that maps it
- **GIVEN** a caller carrying role `A`, mapped to `{"privileges": ["TABLE_GET"], "columns": {"selector": "all"}}`,
  and role `B`, mapped to `["READ_ONLY_ANALYTIC"]`
- **WHEN** it discovers a table with a sensitive column
- **THEN** the column is absent, because `B` is the only role that reads the table and its selector is
  `non_sensitive`
- **AND WHEN** `security.defaults.roles-mapping` maps `A` to `["TABLE_READ"]` while the caller's own provider maps `A`
  as above
- **THEN** the column is still absent: `A` governs through the cross-provider approximation, and since its own
  mapping confers no `TABLE_READ` it carries no selector and resolves to `non_sensitive`

#### Scenario: A selector is never borrowed from another provider
- **GIVEN** provider `P1` maps `analysts` to `["READ_ONLY_SENSITIVE_ANALYTIC"]` and provider `P2` maps `analysts` to
  `["READ_ONLY_ANALYTIC"]`
- **WHEN** a caller authenticated by `P2` carries `analysts` and discovers a table with a sensitive column
- **THEN** its selector for `analysts` is `non_sensitive` and the column is absent
- **AND WHEN** `P2` instead maps `analysts` to nothing, and the caller holds `TABLE_READ` globally through another
  role mapped to `["TABLE_READ"]`
- **THEN** `analysts` carries no selector, and wherever it governs the caller's reads it resolves to `non_sensitive`,
  never to `P1`'s `all`

### Requirement: Saved-query privileges also govern dashboards

The `SAVED_QUERY_READ`, `SAVED_QUERY_WRITE` and `SAVED_QUERY_PUBLISH` privileges SHALL also authorize the
dashboards surface (see [dashboards](../dashboards/spec.md)): `SAVED_QUERY_READ` its reads,
`SAVED_QUERY_WRITE` a `private` dashboard's writes, and `SAVED_QUERY_PUBLISH` a `public` dashboard's writes
and every visibility change. No dashboard-specific privilege SHALL exist, and the closed privilege set is
unchanged.

The object class keeps its name because the authority is the same one: a `public` dashboard publishes the
query bodies its widgets hold, so curating shared dashboards and curating shared saved queries are one
responsibility. As a consequence every bundle holding `SAVED_QUERY_WRITE` — `READ_ONLY_ADMIN`,
`READ_ONLY_ANALYTIC` and `READ_ONLY_SENSITIVE_ANALYTIC` — may keep `private` dashboards, as it may keep
`personal` saved queries, and only a holder of `SAVED_QUERY_PUBLISH` (by default the `FULL_ADMIN` bundle) may
publish one.

#### Scenario: An analyst bundle keeps private dashboards

- **WHEN** a caller holding the `READ_ONLY_ANALYTIC` bundle creates a `private` dashboard
- **THEN** the dashboard is created

#### Scenario: An analyst bundle cannot publish a dashboard

- **WHEN** a caller holding the `READ_ONLY_ANALYTIC` bundle creates a `public` dashboard
- **THEN** the response is `403 forbidden`

### Requirement: Caller values derived from the credential

The system SHALL derive two caller values from an authenticated credential, for use in row policies
(see [table-access-control](../table-access-control/spec.md), "Caller values in row policies") and in queries
(see [structured-query](../structured-query/spec.md), "Caller values in a query filter"). Either MAY be absent; an
absent value is unknown to a policy and to a query alike. In `none` security mode no credential is read, so every
request has neither value.

**`caller.project`** SHALL be the project name of a project API key, and absent for every other
credential.

**`caller.user_hash`** SHALL equal the value DIAL Core writes as `user.id` in its usage log for the same
user, so that it can be compared with a `user_hash` column. It SHALL be derived from three settings:

- `logging-key`: the name of the claim identifying the user;
- `logging-salt`: the salt, a credential;
- `obfuscate-user-email`: default `true`.

With obfuscation on, the value SHALL be the lowercase hexadecimal SHA-256 digest of the UTF-8 bytes of the
salt followed by the claim value. With obfuscation off, it SHALL be the claim value itself. `logging-key`
SHALL name a top-level claim, not a dotted path. For a Bearer JWT and an introspected opaque token the
claim SHALL be a string; for a per-user API key, whose claims are read as lists of strings (a lone string
counting as a list of one, non-string items ignored), it SHALL have exactly one string value. The value
SHALL be absent when `logging-key` is not set, when the claim is missing, when it has any other shape, or
when it is blank.

The settings SHALL be read per identity provider (`providers.<name>.*`) for a Bearer JWT and for an
introspected opaque token, using the provider that authenticated the credential, and from
`security.api-key.*` for a per-user API key, whose claims arrive without naming a provider. A deployment
whose providers use different salts SHALL leave the API-key settings unset, so that per-user API keys have
no user hash rather than a wrong one. A project API key SHALL have no user hash.

`logging-key` set without `logging-salt` while obfuscation is on SHALL fail startup. The salt SHALL NOT be
logged or returned by any endpoint.

#### Scenario: A JWT caller's hash matches the stored column

- **WHEN** a provider is configured with `logging-key` `email` and `logging-salt` `s1`, and a JWT of that
  provider carries `email` `user1@example.com`
- **THEN** the caller's user hash is the lowercase hex SHA-256 of `s1user1@example.com`

#### Scenario: Obfuscation off yields the raw claim

- **WHEN** the same provider sets `obfuscate-user-email` to `false`
- **THEN** the caller's user hash is `user1@example.com`

#### Scenario: A missing or non-string claim yields no hash

- **WHEN** the configured claim is absent from the token, is an array of several values, or is blank
- **THEN** the caller has no user hash

#### Scenario: A provider without the settings yields no hash

- **WHEN** a caller authenticates through a provider that sets no `logging-key`
- **THEN** the caller has no user hash, and authentication succeeds as before

#### Scenario: A per-user API key uses the API-key settings

- **WHEN** `security.api-key.logging-key` and `security.api-key.logging-salt` are set, and Core's
  introspection of a per-user key returns that claim with one string value
- **THEN** the caller's user hash is derived from that value with the API-key salt

#### Scenario: A project API key has a project and no hash

- **WHEN** a project API key of project `P1` authenticates
- **THEN** the caller's project is `P1` and it has no user hash

#### Scenario: none mode yields no caller values

- **WHEN** the service runs in `none` security mode and a request carrying a Bearer JWT whose configured claim is set
  runs a query filtering `user_hash = caller.user_hash`
- **THEN** the request has no user hash and no project, and the query returns no rows

#### Scenario: A key without a salt fails startup

- **WHEN** a provider sets `logging-key`, leaves `logging-salt` unset and does not turn obfuscation off
- **THEN** startup fails naming the provider and the missing setting

### Requirement: Encoded path separators are refused

The service SHALL refuse with HTTP 400 a request whose path carries a percent-encoded slash (`%2F`, `%2f`) or
percent-encoded percent sign (`%25`) in a path segment, on every path it serves and in both security modes, so no
encoded character acts as a path separator when a request is matched to a handler or to an authentication rule, and
none reaches a handler inside a path variable. No `/v1` endpoint carries a value that would need one in a path
segment: a value that may contain any character, such as the role of a table access entry (see
`table-access-control`, "Role-keyed access API"), travels as a query parameter. Every other rule of the request
firewall SHALL stay: a path carrying `;`, `\`, `//` (encoded or not), an encoded `.`, a NUL, carriage-return or
line-feed character, U+2028 or U+2029, or a segment that is exactly `.` or `..`, SHALL be refused.

A request the service's request firewall refuses SHALL be answered as `ErrorView` `400 bad_request`, in both security
modes. A request the servlet container rejects before the service sees it (an encoded slash or an encoded NUL, for
two) gets the container's own `400` response, which is not an `ErrorView`; the service promises only HTTP 400 for
those.

#### Scenario: An encoded slash in a path segment is refused

- **WHEN** a caller holding `TABLE_GET` globally reads `GET /v1/tables/a%2Fb`
- **THEN** the response is HTTP 400, in either security mode

#### Scenario: An encoded traversal never leaves its public path

- **WHEN** an anonymous caller in `oidc` mode requests `/actuator/health/%2F..%2Fenv`
- **THEN** the response is HTTP 400, and the request reaches no endpoint

#### Scenario: A firewall refusal is an ErrorView

- **WHEN** a caller requests a `/v1` path carrying `%3B` (an encoded `;`) in a path segment
- **THEN** the response is an `ErrorView` with `status` 400 and `error` `bad_request`

### Requirement: Table management and query privilege implication

The table privileges SHALL form two independent families. **Management**, `TABLE_GET`, reaches a table's definition
on the catalog read surface; `TABLE_MODIFY` confers it. **Query**, `TABLE_READ`, reaches the table's rows and every
query surface: the query entity list, schema discovery, translation, SQL validation, execution, CSV export and the
Flight SQL surface. Neither family SHALL confer the other: `TABLE_READ` SHALL imply nothing, and `TABLE_GET` and
`TABLE_MODIFY` SHALL confer no query access. There SHALL be no list privilege below `TABLE_GET`: the catalog listing
is filtered at `TABLE_GET` (see `table-management`, "Catalog reads require a table privilege"). No privilege SHALL
act as a clearance on sensitive columns (see **Sensitive column authorization**).

Implication SHALL be admitted only where it is **disclosure-monotone** — the implied privilege
reveals a strict subset of what the granting privilege already reveals — or where the granting
privilege authorizes **editing documents by whole-document replace**, which presupposes reading them,
and **no read check consults the granting privilege**. Then, whatever else a caller holds, the granting
privilege adds exactly the implied read to what it may see. It SHALL be transitive.
The complete set of direct implications SHALL be:
`TABLE_MODIFY → TABLE_GET`, `SAVED_QUERY_WRITE → SAVED_QUERY_READ`,
`SAVED_QUERY_PUBLISH → SAVED_QUERY_READ`, and `SETTINGS_WRITE → SETTINGS_READ`.
`TABLE_WRITE` SHALL imply nothing: a caller holding only `TABLE_WRITE` on a table SHALL NOT be able
to list it, read its schema, or read its rows. In particular the service SHALL NOT admit
`TABLE_WRITE → TABLE_READ`.

`SAVED_QUERY_WRITE → SAVED_QUERY_READ` and `SAVED_QUERY_PUBLISH → SAVED_QUERY_READ` are admitted on the
second ground. Saved queries and dashboards are edited by whole-document replace, so an editor has to
read the document it replaces, and a dashboard replace carries the `generation` that read returned (see
`dashboards`). Without the read, a write grant could create and delete, but could edit only what its
holder remembered. The proviso holds because every saved-query and dashboard read — the live read, the
saved-query revision endpoint and the activity feed — decides visibility from scope, visibility and owner
alone, and no read check consults either write privilege. A `personal` saved query and a `private`
dashboard SHALL be visible to their owner only, whatever privileges another caller holds. Each edge
therefore discloses exactly what `SAVED_QUERY_READ` does on its own. That is:
- `common` saved queries;
- their revisions at `GET /v1/saved-queries/{id}/revision/{rev}`, including revisions from before a query
  became `common`;
- the holder's own `personal` saved queries and `private` dashboards;
- `public` dashboards.

The edges widen a `roles-mapping` that names `SAVED_QUERY_WRITE` or `SAVED_QUERY_PUBLISH` without
`SAVED_QUERY_READ` to that reach. No bundle's authority widens, since every bundle holding either write
already held the read. `TABLE_WRITE` does not qualify on the same ground: a row insert appends and
replaces nothing, so it edits no document.

`SETTINGS_WRITE → SETTINGS_READ` is admitted on the same second ground. A setting is written by
whole-document replace (see `instance-settings`), so an author has to read what it replaces, and the read
check consults `SETTINGS_READ` alone. A setting is one instance-wide document with no owner or visibility,
so the edge discloses exactly what `SETTINGS_READ` does on its own: every stored setting.

`SAVED_QUERY_PUBLISH` SHALL NOT imply `SAVED_QUERY_WRITE`, nor the reverse, for the reason `TABLE_WRITE`
implies nothing pointed the other way: the two name different scopes rather than two rungs of one, and a
write privilege is not a disclosure. What makes either authorize a write on its own is that each
saved-query and dashboard write endpoint defers its check to the point where the request body's `scope`
or `visibility` is known (see `saved-queries` and `dashboards`).

Implication SHALL be **derived when a check runs**, never materialised into stored access entries: a
role's entry SHALL return exactly the privileges that were written to it (see `table-access-control`, "Role-keyed
access API").

#### Scenario: The top rung reads without a separate read grant
- **WHEN** a caller holds `TABLE_READ` on a table and nothing else
- **THEN** the caller can discover the table's query schema and query its rows through the columns its read-column
  policy admits, with no `get` grant alongside, while the catalog listing omits the table and
  `GET /v1/tables/{name}` answers `404 not_found`

#### Scenario: An all selector does not read without a verb
- **WHEN** a caller's only role is mapped to `{"privileges": ["TABLE_GET"], "columns": {"selector": "all"}}`
- **THEN** the caller can list every table and read its definition, but cannot discover any table's query schema
  or read its rows

#### Scenario: Write confers no read
- **WHEN** a caller holds only `TABLE_WRITE` on a table
- **THEN** the table is absent from catalog listings and query discovery for that caller, and any
  attempt to read it fails as though the table did not exist

#### Scenario: A saved-query write grant reads
- **WHEN** a caller holds only `SAVED_QUERY_WRITE`
- **THEN** it may list and read its own `personal` saved queries, every `common` saved query and that
  query's revisions, its own `private` dashboards and every `public` dashboard, while a write at
  `common` scope or `public` visibility is still refused `403 forbidden` because that requires
  `SAVED_QUERY_PUBLISH`

#### Scenario: Publishing confers the read but no personal write
- **WHEN** a caller holds only `SAVED_QUERY_PUBLISH`
- **THEN** it may create, replace and delete `common` saved queries and read every `common` saved query
  and `public` dashboard, while a write at `personal` scope is refused `403 forbidden` because that
  requires `SAVED_QUERY_WRITE`

#### Scenario: A settings write grant reads the settings
- **WHEN** a caller holds only `SETTINGS_WRITE`
- **THEN** it may read and replace the stored settings, and holds no other privilege

#### Scenario: No privilege reads another caller's personal saved query
- **WHEN** a caller holding every privilege reads another caller's `personal` saved query by id, at a
  revision, or through the activity feed
- **THEN** the read answers `404 not_found`, or the feed omits its activities

#### Scenario: Modify confers schema visibility
- **WHEN** a caller holds only `TABLE_MODIFY` on a table
- **THEN** the caller can list the table and read its definition with its complete column inventory, sensitive
  columns included, but cannot discover its query schema or read its rows

#### Scenario: A stored entry is returned as written
- **WHEN** a role's entry on a table carries `read` only, and the caller then reads that role's entry
- **THEN** the entry carries `privileges` `["read"]`, with no derived `get`

#### Scenario: Get confers no query access
- **WHEN** a caller holds only `TABLE_GET` on a table
- **THEN** it lists the table and reads its complete definition, while the query entity list omits the table, its
  query schema is `404 not_found`, and translation, SQL validation and execution report it as an unknown entity

### Requirement: Classification edits require management modify

A privilege SHALL be evaluated on two axes: what it **discloses**, and what it lets its holder
**change in order to disclose more**. The operation that widens access to a sensitive column is
changing whether the column is sensitive: clearing the flag widens every `non_sensitive` reader of the table, the
caller included. It SHALL require `TABLE_MODIFY`. Schema authority is administrative: a holder of `TABLE_MODIFY`
already adds, redefines and drops the table's columns, irreversibly, and is trusted with the table's metadata as a
whole, classification included. Read-column policies govern what users read; they do not divide administration, so
there is no administrator who manages a table except its sensitive columns. A `modify` grant makes its role that
table's administrator, and only a holder of global `TABLE_GRANT` can make one. No clearance, read privilege or
read-column policy SHALL be required for it.

Accordingly, every operation that declares or changes a column's `sensitive` flag SHALL require
`TABLE_MODIFY` on that table, global or granted. This applies in either
direction, on a `PATCH .../schema` `update`, on an `add` that declares the column `sensitive`, and on a
`POST .../schema` definition. `TABLE_GRANT` SHALL NOT be required, and SHALL NOT suffice on its own.

A request by a caller lacking `TABLE_MODIFY` that attempts it SHALL be rejected with `403` and the
`ErrorView` error code `forbidden`. Every column of the table is visible to a holder of `TABLE_MODIFY` on the
management surface (see `table-management`), so no column the request names is hidden from it.

Changing a column's classification SHALL NOT edit any access entry: an explicit `columns` list that names the column
keeps naming it, and a live selector follows the new classification from the next request on (see **Sensitive
column authorization**).

The restriction that a cursor column may not be made sensitive (see `table-management`) SHALL continue to apply on
top of this, and so SHALL the refusal of every modifying operation on a `system` table.

#### Scenario: A modify grantee with no read access declassifies a column
- **WHEN** a caller holding `TABLE_MODIFY` on a table, and no `TABLE_READ` or read-column policy that admits its
  sensitive columns, submits a schema patch clearing `sensitive` on one of them
- **THEN** the change is applied, because no clearance exists to lack and the column is visible to the caller on the
  management surface, and every `non_sensitive` policy on the table admits the column from the next request on

#### Scenario: A modify grantee with no read access classifies a column
- **WHEN** the same caller submits a schema patch setting `sensitive: true` on a column, or
  adds a column declared `sensitive: true`
- **THEN** the change is applied, subject to the cursor-column restriction, and every `non_sensitive` policy on the
  table omits the column from the next request on

#### Scenario: A delegated owner changes the flag in both directions
- **WHEN** a caller whose provider role's entry on a table carries `modify`, holding no
  global privilege, sets `sensitive` on one column and clears it on another
- **THEN** both changes are applied, subject to the cursor-column restriction

#### Scenario: A grant holder alone may not change the flag
- **WHEN** a caller holding `TABLE_GRANT` but not `TABLE_MODIFY` on the
  table submits a schema patch changing `sensitive`
- **THEN** the request is rejected with `403 forbidden`, because the schema endpoint requires
  `TABLE_MODIFY`

#### Scenario: Classifying a column leaves explicit lists as they are
- **GIVEN** role `X`'s entry on a table carries `read` and `columns` `["model", "project_id"]`, and role `Y`'s entry
  carries `read` and `columns` `{"selector": "non_sensitive"}`
- **WHEN** a caller holding `TABLE_MODIFY` on the table marks `model` sensitive
- **THEN** `X`'s entry still lists `model` and a caller carrying only `X` still reads it, while a caller carrying only
  `Y` no longer does

