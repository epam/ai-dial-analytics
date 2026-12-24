## MODIFIED Requirements

### Requirement: Catalog metadata honors the caller's column visibility

Catalog RPCs SHALL resolve the catalog under the Flight caller's identity, exactly as the statement
path does, so a column the caller's effective read-column policy excludes — among them a `sensitive`
column under the `non_sensitive` selector — is absent from the metadata as well as from query results.
A caller whose effective read-column policy on the table that owns a `sensitive` column does not admit it
SHALL NOT be able to learn from any catalog RPC that the column exists; one whose policy admits it (the
`all` selector, or an explicit list naming it) sees it with no further clearance. When
`security.mode=none` the filtering fails open, matching the query path.

#### Scenario: Sensitive columns absent from a read-only caller's table schema

- **WHEN** `security.mode=oidc` and a caller holding `TABLE_READ` under the `non_sensitive` selector calls
  `CommandGetTables` with
  `include_schema=true` for `dial_usage_log`, whose `jwt_claims` and `request_tags` columns are
  marked `sensitive`
- **THEN** the returned Arrow schema carries neither `jwt_claims` nor `request_tags`, while a
  caller whose effective read-column policy admits both (the `all` selector, or an explicit list naming
  them) receives a schema for the same entity carrying both

### Requirement: The Flight surface authorizes per RPC by privilege

The Flight SQL surface SHALL authorize each RPC by the privilege that RPC requires, rather than by
testing the caller for an application role. Statement execution (`GetFlightInfo` and `DoGet`) SHALL
require `TABLE_READ` on every table the statement resolves. The metadata RPCs (`GetTables`,
`GetCatalogs`, `GetDbSchemas`, `GetTableTypes`, `GetSqlInfo`) SHALL apply the same per-table filter
as the HTTP discovery surface and SHALL omit tables the caller may not read.

Because Flight is an execution protocol, it SHALL NOT advertise a table that a subsequent `DoGet`
would refuse: `GetTables` SHALL be filtered by `TABLE_READ`, not by `TABLE_GET`, even though it
returns schema information. The HTTP query discovery surface applies the same `TABLE_READ` filter, so
a caller holding only `TABLE_GET` on a table sees that table on the HTTP management surface
(`GET /v1/tables`) and neither in query discovery nor over Flight.

The gate SHALL NOT test the caller for an application role or for any particular privilege, because a
caller authorized entirely by per-table grants holds none globally and is exactly the caller those grants
exist for. Nor SHALL it reject a caller holding no privilege and carrying no provider role: every
authenticated caller carries the grantee `*`, so such a caller reaches every table granting `*` and is
served an empty catalog only when none does. Refusal by the per-RPC checks SHALL use the Flight surface's
existing error mapping.

#### Scenario: A grant-only caller reaches Flight

- **GIVEN** a credential that maps to no privilege but carries a provider role named in a table's
  `read` list
- **WHEN** it authenticates to the Flight surface
- **THEN** it is admitted, and `GetTables` returns that table

#### Scenario: A caller with no role reaches a table granted to everyone

- **GIVEN** a table whose `read` list is `["*"]`
- **WHEN** a credential that maps to no privilege and carries no provider role authenticates
- **THEN** it is admitted, and `GetTables` returns that table, which it does not list once `*` is revoked

#### Scenario: Metadata is filtered to readable tables

- **GIVEN** two tables, one of which grants the caller's provider role `read`
- **WHEN** the caller calls `GetTables`
- **THEN** only the granted table is returned

#### Scenario: A statement over an unreadable table is refused

- **WHEN** the caller executes a statement naming the other table
- **THEN** the statement fails as referring to an unknown entity, without revealing that it exists

#### Scenario: A get-only grant does not appear over Flight

- **GIVEN** a table whose `get` list contains the caller's provider role and whose `read` list does
  not
- **WHEN** the caller calls `GetTables`
- **THEN** that table is absent, while `GET /v1/tables/{name}` over HTTP returns it

#### Scenario: Flight honours per-table grants for an API-key caller

- **GIVEN** a DIAL API key whose Core role appears in a table's `read` list, and which holds no
  global read privilege
- **WHEN** the key is used to execute a statement over Flight against that table
- **THEN** the statement resolves and executes, whichever surface first introspected the key
