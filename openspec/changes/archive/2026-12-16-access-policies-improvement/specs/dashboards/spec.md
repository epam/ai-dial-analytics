## MODIFIED Requirements

### Requirement: Visibility and privilege authorization

In `oidc` mode a dashboard's visibility SHALL decide who may see and who may write it, using the
saved-query privileges:

- **`private`** — visible only to the caller whose identity equals its `owner_id`. Creating one, and
  replacing or deleting a stored one, SHALL require `SAVED_QUERY_WRITE` and SHALL be possible only on the
  caller's own rows. A publisher withdrawing a `public` dashboard is the one write that leaves another
  caller's `private` row behind (see below).
- **`public`** — visible to any caller holding `SAVED_QUERY_READ`, which `SAVED_QUERY_WRITE` and
  `SAVED_QUERY_PUBLISH` both confer by implication (see `authentication`), so every writer sees it.
  Creating, replacing or deleting one SHALL require `SAVED_QUERY_PUBLISH`.

A `private` dashboard SHALL be visible to its owner alone, whatever privileges another caller holds: a
publisher, or a holder of every privilege, sees the `public` dashboards and its own `private` ones.

Every `/v1/dashboards` read endpoint SHALL require `SAVED_QUERY_READ`, held directly or through
`SAVED_QUERY_WRITE` or `SAVED_QUERY_PUBLISH`; a caller holding none of them SHALL be refused
`403 forbidden` on every read. A caller holding `SAVED_QUERY_PUBLISH` alone therefore reads the `public`
dashboards it curates, as it reads `common` saved queries. Every caller that reaches a write's lookup
holds `SAVED_QUERY_READ` by implication, so a `public` dashboard is visible on every write path that gets
that far.

Publishing is reused rather than given a privilege of its own because publishing a dashboard publishes its
inline queries: a `public` dashboard shows every viewer its inline bodies unredacted, and those are often
copies of the author's personal saved queries. A separate dashboard-publish privilege would let a caller
without `SAVED_QUERY_PUBLISH` put a query definition in front of everyone.

A replace that changes `visibility` SHALL satisfy the write rule for **both** the stored and the requested
visibility, so changing visibility in either direction requires `SAVED_QUERY_PUBLISH`, and a caller without
it can neither publish its own dashboard nor withdraw a `public` one. Ownership is preserved across the
change, so a publisher withdrawing another caller's `public` dashboard returns it to its owner as a
`private` dashboard the publisher can no longer see. From then on every write to it, re-publishing included,
needs `SAVED_QUERY_WRITE`. An owner holding `SAVED_QUERY_PUBLISH` without `SAVED_QUERY_WRITE`, which no
built-in bundle confers, can still read the withdrawn dashboard but SHALL be refused `403 forbidden` on every
write to it until it is granted `SAVED_QUERY_WRITE`.

A dashboard the caller may not see SHALL be indistinguishable from one that does not exist: for a caller
that passes the privilege checks preceding the lookup (the read gate, or the write-authority check), a
read, replace or delete addressed to it SHALL respond `404 not_found`, never `403`. A caller refused by
those checks gets `403` for every id alike, so that `403` says nothing about the id either. The visibility rule SHALL be applied as
part of the lookup, so the two cases share one path. A refused write on a dashboard the caller **can** see
SHALL respond `403 forbidden`. A caller holding neither `SAVED_QUERY_WRITE` nor `SAVED_QUERY_PUBLISH` SHALL
be refused `403 forbidden` on every write before any lookup, so a write cannot be used to probe which ids
exist.

The bodies a `public` dashboard returns SHALL NOT be redacted for the reader. Executing a widget stays
subject to the reader's own table grants, effective read-column policies and row policies on the query
surface.

#### Scenario: A private dashboard is invisible to another caller

- **GIVEN** a `private` dashboard owned by one caller
- **WHEN** a different caller holding `SAVED_QUERY_READ`, `SAVED_QUERY_WRITE` and `SAVED_QUERY_PUBLISH`
  reads, replaces or deletes it by id
- **THEN** the response is `404` with machine code `not_found`, and the dashboard is unchanged

#### Scenario: A publish-only caller curates public dashboards

- **WHEN** a caller holding `SAVED_QUERY_PUBLISH` only creates a `public` dashboard, replaces it with the
  `generation` its create response returned, and deletes a `public` dashboard another caller created
- **THEN** the create is `201`, the replace `200` and the delete `204`, and a `GET` of the `public`
  dashboard it created is `200`

#### Scenario: A publisher does not see another caller's private dashboard

- **GIVEN** a `private` dashboard owned by one caller
- **WHEN** a different caller holding `SAVED_QUERY_PUBLISH` reads it by id or lists dashboards
- **THEN** the read is `404 not_found` and the list omits it

#### Scenario: A publish-only caller cannot withdraw a dashboard

- **WHEN** a caller holding `SAVED_QUERY_PUBLISH` only replaces a `public` dashboard it created, with its
  current `generation` and `visibility` of `private`
- **THEN** the response is `403` with machine code `forbidden`, because the `private` side requires
  `SAVED_QUERY_WRITE`

#### Scenario: A write grant reads public dashboards

- **WHEN** a caller holding `SAVED_QUERY_WRITE` only lists dashboards and reads a `public` dashboard another
  caller created
- **THEN** both responses are `200`, the list includes that dashboard, and its `permissions.write` is
  `false`

#### Scenario: A write grant cannot write a public dashboard it sees

- **WHEN** the same caller deletes that `public` dashboard
- **THEN** the response is `403` with machine code `forbidden`, and the dashboard is not deleted

#### Scenario: A public dashboard is readable with SAVED_QUERY_READ

- **WHEN** a caller holding `SAVED_QUERY_READ` but not `SAVED_QUERY_PUBLISH` reads a `public` dashboard
  another caller created
- **THEN** the response is `200` with the full dashboard

#### Scenario: Writing a public dashboard requires SAVED_QUERY_PUBLISH

- **WHEN** a caller holding `SAVED_QUERY_READ` and `SAVED_QUERY_WRITE` but not `SAVED_QUERY_PUBLISH` creates
  a `public` dashboard, or replaces or deletes an existing one — including one it owns
- **THEN** the response is `403` with machine code `forbidden`, and nothing changes

#### Scenario: A non-publisher cannot publish its own dashboard

- **GIVEN** a `private` dashboard owned by a caller without `SAVED_QUERY_PUBLISH`
- **WHEN** that caller replaces it with `visibility` of `public`
- **THEN** the response is `403` with machine code `forbidden` and the stored visibility is unchanged

#### Scenario: Withdrawing a public dashboard requires SAVED_QUERY_PUBLISH

- **GIVEN** a `public` dashboard
- **WHEN** a caller holding `SAVED_QUERY_READ` and `SAVED_QUERY_WRITE` but not `SAVED_QUERY_PUBLISH`
  replaces it with `visibility` of `private`
- **THEN** the response is `403` with machine code `forbidden`

#### Scenario: A publisher may change visibility

- **WHEN** a caller holding `SAVED_QUERY_READ`, `SAVED_QUERY_WRITE` and `SAVED_QUERY_PUBLISH` publishes its
  own `private` dashboard
- **THEN** the response is `200`, the dashboard is `public`, and its `owner_id` is unchanged

#### Scenario: Withdrawing another caller's public dashboard returns it to its owner

- **GIVEN** a `public` dashboard owned by one caller
- **WHEN** a different caller holding `SAVED_QUERY_WRITE` and `SAVED_QUERY_PUBLISH` replaces it with
  `visibility` of `private`
- **THEN** the response is `200`, the dashboard keeps its original `owner_id`, the owner can read it, and a
  subsequent read by the withdrawing caller is `404 not_found`

#### Scenario: A publish-only owner cannot change its withdrawn dashboard

- **GIVEN** a `public` dashboard owned by a caller holding `SAVED_QUERY_PUBLISH` but not `SAVED_QUERY_WRITE`
- **WHEN** a different caller holding `SAVED_QUERY_WRITE` and `SAVED_QUERY_PUBLISH` withdraws it to `private`
- **THEN** the owner can still read it, with `permissions.write` `false`, and the owner's replace, re-publish
  or delete of it is `403 forbidden`

#### Scenario: Reading without SAVED_QUERY_READ is forbidden

- **WHEN** a caller holding `TABLE_READ` but no saved-query privilege lists dashboards
- **THEN** the response is `403` with machine code `forbidden`

#### Scenario: A caller with no write privilege learns nothing from a write

- **WHEN** a caller holding `SAVED_QUERY_READ` only deletes an id that does not exist, and deletes the id of
  a `public` dashboard
- **THEN** both responses are `403` with machine code `forbidden`
