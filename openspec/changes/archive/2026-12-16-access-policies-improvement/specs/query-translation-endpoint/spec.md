## MODIFIED Requirements

### Requirement: Translation endpoints share the query surface's access rules

Both translation endpoints SHALL be governed by the same authentication rules as the other
`/v1/queries` endpoints, and SHALL be documented in the service's OpenAPI description. Auth failures
return the standard 401/403 `ErrorView`s.

Authorization SHALL require `TABLE_READ` on every table the request resolves, held globally or granted on the
table, an enrichment's `TABLE_READ` being its source's (see [table-access-control](../table-access-control/spec.md)):
the bar execution resolves at. `TABLE_GET`, held alone or implied by `TABLE_MODIFY`, SHALL NOT authorize
translation. Translation validates against the resolved catalog model and returns SQL or a structured query, and
never contacts ClickHouse, but query metadata belongs to the query family: a translation names the entities and
fields a query may reference, so it resolves at the bar execution uses, and a request that translates is one the same
caller may execute. A caller lacking `TABLE_READ` on
a resolved table SHALL be refused as though the table did not exist — `400 bad_request` reporting an
unknown entity, relation or field, never `403`.

The columns a request may reference SHALL be exactly those the caller's effective read-column policy admits, as for
execution (see [table-access-control](../table-access-control/spec.md), "Column visibility by caller role"). A column
the policy excludes, a `sensitive` column under the `non_sensitive` selector included, SHALL be refused with the
ordinary unknown-field error. A column the policy admits SHALL translate with no further clearance, whether or not it
is classified sensitive. A change to a policy, or to a column's classification that a selector reads, SHALL apply
from the next request.

#### Scenario: Unauthenticated caller rejected in oidc mode

- **WHEN** security mode is `oidc` and an unauthenticated client posts to `/v1/queries/translate` or `/v1/queries/translate-sql`
- **THEN** the response is a 401 `ErrorView` with code `unauthorized`

#### Scenario: Translation needs only schema visibility

- **GIVEN** a table whose `get` list contains the caller's provider role and whose `read` list does
  not
- **WHEN** the caller posts a statement against that entity to `/v1/queries/translate-sql`
- **THEN** the response is `400 bad_request` reporting an unknown relation
- **AND WHEN** the caller posts the same statement to `/v1/queries/execute-sql`
- **THEN** the response reports an unknown relation

#### Scenario: An entity the caller cannot get is unknown

- **WHEN** the caller posts a statement naming a table it holds no `TABLE_READ` on, whatever management privilege
  it holds there
- **THEN** the response is `400 bad_request` reporting an unknown relation, and does not reveal that
  the table exists

#### Scenario: A reader without management get translates

- **GIVEN** a table on which the caller's provider role's entry carries `privileges` `["read"]` and `columns`
  `{"selector": "all"}`, the caller holding no global privilege
- **WHEN** the caller posts a statement over the table's columns to `/v1/queries/translate-sql`, and its result to
  `/v1/queries/translate`
- **THEN** both translations succeed, and ClickHouse is not contacted

#### Scenario: A sensitive column cannot be translated without entitlement

- **WHEN** a caller holding `TABLE_READ` whose read-column policy on the owning table is the `non_sensitive`
  selector posts a query referencing a sensitive column
- **THEN** the response is `400 bad_request` reporting an unknown field
- **AND WHEN** the caller's role entry on that table carries `read` and an explicit `columns` list naming that column
- **THEN** the query translates, with no further clearance

#### Scenario: A column outside an explicit list is unknown

- **GIVEN** a caller whose only governing role on a source carries `read` and `columns` `["model"]`
- **WHEN** it posts `SELECT project_id FROM <source>` to `/v1/queries/translate-sql`
- **THEN** the response is `400 bad_request` reporting an unknown field, as `/v1/queries/execute-sql` reports it

