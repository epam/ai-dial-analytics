## MODIFIED Requirements

### Requirement: Rate events are captured from the ingest pipeline

The service SHALL emit a `rate_analytics` row during the same blob-ingest pipeline that populates
`dial_usage_log`, but ONLY for a record whose `request.uri` ends with `/rate`, whose `request.method` equals `POST`
**and** whose `response.status` is a 2xx, which means the call was answered successfully. A rate call that failed, or
that the producer refused, is not a rating even though its request body can still carry a `rate` and a `comment`, so a
record whose status is not a 2xx, or that reports no status, MUST NOT produce a `rate_analytics` row. A record that does
not match these conditions MUST NOT produce a `rate_analytics` row either. Emitting a `rate_analytics` row MUST NOT alter
the record's `dial_usage_log` row: a matching record produces both rows, and a rate call that does not match still has
its `dial_usage_log` row, with its status.

A `rate_analytics` row written before this condition existed for a call that had failed stays in the table: ingest
never deletes a row, and re-ingesting the call does not remove it.

#### Scenario: A rate request produces a rate_analytics row

- **WHEN** an ingested record has `request.uri` ending in `/rate`, `request.method` = `POST` and `response.status` `200`
- **THEN** the service writes a `rate_analytics` row in addition to the record's `dial_usage_log` row

#### Scenario: A non-rate request produces no rate_analytics row

- **WHEN** an ingested record's `request.uri` does not end in `/rate` or its method is not `POST`
- **THEN** the service writes no `rate_analytics` row for that record, and its `dial_usage_log` row is
  unaffected

#### Scenario: A failed rate call is not a rating

- **WHEN** an ingested record has `request.uri` ending in `/rate`, `request.method` = `POST`, `response.status` `500`,
  and a `request.body` whose `rate` is `1`
- **THEN** the service writes no `rate_analytics` row for that record, and its `dial_usage_log` row has
  `response_status` 500

#### Scenario: A refused rate call is not a rating

- **WHEN** an ingested record has `request.uri` ending in `/rate`, `request.method` = `POST` and `response.status` `404`
- **THEN** the service writes no `rate_analytics` row for that record

#### Scenario: A rate call that reports no status is not a rating

- **WHEN** an ingested record has `request.uri` ending in `/rate` and `request.method` = `POST`, and no `response.status`
- **THEN** the service writes no `rate_analytics` row for that record
