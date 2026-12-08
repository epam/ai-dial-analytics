# ADAS 0.25 — upgrade guide

From **ADAS 0.24** to **0.25**. On an older build, first follow [`release-0.24-upgrade.md`](release-0.24-upgrade.md).

**Where changes go.** Make every change in the deployment's Helm values, not inside a running pod. A change made with
`kubectl edit` is lost on the next redeploy.

---

## Checklist

| # | Step | Required |
|---|---|---|
| 1 | [Deploy](#1-deploy) | Yes |
| 2 | [Switch the log shipper to zstd](#2-switch-the-log-shipper-to-zstd) | Optional, after step 1 |
| 3 | [Tell operators of the failure ledger](#changes-for-operators-of-the-failure-ledger) | Yes |
| 4 | [Tell owners of generated API clients](#changes-for-owners-of-generated-api-clients) | Yes |

---

## 1. Deploy

Deploy ADAS 0.25. No migration or new property is needed.

## 2. Switch the log shipper to zstd

ADAS 0.25 reads usage-log blobs compressed with **gzip or zstd**. It detects the format from each blob's leading bytes,
not its name, so blobs of both formats can sit under the same prefix. A shipper writing zstd spends far less CPU on
compression than one writing gzip, and its blobs are smaller.

1. **Deploy ADAS 0.25 first.** An older ADAS parks every zstd blob as `corrupt_gzip`.
2. Set the shipper's blob sink to zstd, for example `compression: zstd` on a Vector `azure_blob`, `aws_s3` or
   `gcp_cloud_storage` sink. Every other reader of the blob prefix must also read zstd.
   **Keep the zstd level at 19 or below** (the default, 3, balances CPU and ratio well), and leave long-distance
   matching off. ADAS reads a zstd window of up to 8 MiB; levels 20 and above, and long-distance matching, use larger
   windows, and ADAS parks a blob with such a window as `unsupported_format`.
3. Watch the switch on the `sync.blobs.format` counter: the `format=zstd` series rises as `format=gzip` falls. The
   `format=unsupported` series stays at zero; it also counts zstd blobs refused for a window over 8 MiB.
4. Check that the failure ledger has no `corrupt_zstd` or `unsupported_format` entries:

   ```bash
   curl -s "<adas>/v1/data-sync/failures?reason=corrupt_zstd"
   curl -s "<adas>/v1/data-sync/failures?reason=unsupported_format"
   ```

**Rollback.** Switch the shipper back to gzip **before** rolling ADAS back past 0.25, and roll ADAS back only once no
zstd blob is left to read. If an older ADAS has already parked zstd blobs as `corrupt_gzip`, upgrade again and requeue
them:

```bash
curl -s -X POST "<adas>/v1/data-sync/failures/retry" -H 'Content-Type: application/json' \
  -d '{"state": "parked", "reason": "corrupt_gzip"}'
```

---

## Changes for operators of the failure ledger

| Change | What they must do |
|---|---|
| New reason `corrupt_zstd` (deterministic): a zstd blob whose stream is invalid. | Include it in alerts and dashboards on parked failures. |
| New reason `unsupported_format` (deterministic): a blob whose leading bytes are neither gzip nor zstd, or a zstd blob whose window is over 8 MiB (zstd level 20 or above, or long-distance matching). **A blob with no gzip header was `corrupt_gzip` before**; it is now `unsupported_format`. Entries already recorded keep their code. | Filters and requeues by `reason=corrupt_gzip` no longer match such blobs; use `unsupported_format`. |
| A zstd stream that ends early is `read_error` (transient), like a gzip stream that ends early. | None. |

Exact rules: [`data-sync`](../openspec/specs/data-sync/spec.md),
[`data-sync-failures`](../openspec/specs/data-sync-failures/spec.md).

---

## Changes for owners of generated API clients

[`openapi.json`](openapi.json) now admits more of what the service already reads. The wire format does not change.
A client generated from the document may need a code change when it is regenerated.

| Change | What they must do |
|---|---|
| These request members admit `null`: a query literal's `value` (sent with `value_type` `null`), an access entry's `rows` (`PUT /v1/tables/{name}/access`), a schema patch's `ttl`, and the `time` of a saved query and a dashboard. Each reference member is published as `oneOf` its schema and `null`. | Regenerate; code that builds these members may now pass `null`. |
| Free-form objects publish `additionalProperties: true`: the dashboard and widget `settings`, in requests and responses, and the OTLP export request bodies. Generated clients typed them as objects with no members. | Regenerate; drop casts or workarounds that sent settings past the old type. |

Exact rules: [`openapi-document`](../openspec/specs/openapi-document/spec.md), "Published schemas describe the wire
format".
