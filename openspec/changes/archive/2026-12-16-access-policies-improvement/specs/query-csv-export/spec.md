## MODIFIED Requirements

### Requirement: CSV endpoints inherit query access control

The CSV endpoints SHALL be authorized exactly as the JSON execution endpoints (see `authentication`):
in `oidc` mode the caller SHALL hold `TABLE_READ` on every table the query resolves, globally or granted
on that table, and a table it may not read SHALL be reported as an unknown entity. A column the caller's
effective read-column policy on the owning table excludes — a sensitive column under the `non_sensitive`
selector among them — SHALL be invisible to that caller — absent from a wildcard projection's header and
records, and rejected as an unknown field when referenced. A sensitive column the policy admits (the `all`
selector, or an explicit list naming it) SHALL export with no further clearance. No endpoint-specific
access rule SHALL be added.

#### Scenario: Unauthenticated caller rejected in oidc mode

- **WHEN** `security.mode=oidc` and a client posts to `/v1/queries/execute-csv` without credentials
- **THEN** the response is HTTP 401 `unauthorized` in the `ErrorView` shape

#### Scenario: Sensitive column is an unknown field for a read-only caller

- **WHEN** a `READ_ONLY_ADMIN` caller posts a query referencing a sensitive column to either CSV
  endpoint
- **THEN** the response is HTTP 400 `bad_request` in the `ErrorView` shape, exactly as the JSON
  counterpart rejects it, and no CSV is produced

#### Scenario: A read-only caller executes to CSV

- **WHEN** a `READ_ONLY_ADMIN` caller posts a valid query over non-sensitive columns to either CSV
  endpoint
- **THEN** the response is HTTP 200 CSV

#### Scenario: An explicitly listed sensitive column exports

- **GIVEN** a caller whose only reading role carries, on the queried table, an explicit column list naming a
  sensitive column
- **WHEN** it posts a query selecting that column to either CSV endpoint
- **THEN** the response is HTTP 200 CSV whose header and records carry the column
