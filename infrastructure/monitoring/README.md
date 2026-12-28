# CommerceOS Monitoring & Error Reporting Templates (`MON-01`)

Status: **Template Only** — external Sentry/Prometheus/Alertmanager account connection remains **`PENDING_USER_ACTION`** under `R-07` / `MON-01`. Zero external alerts are sent during local development or rehearsal.

## Existing Emitted Metrics (Micrometer)

The backend already emits authoritative meters across:

- `commerceos.payments.reconciliation.backlog.{webhooks,pending_transactions,unresolved_attempts}`
- `commerceos.payments.reconciliation.oldest_webhook_age_seconds`
- `commerceos.payments.refunds.backlog.{requested,submitted_pending,ambiguous,exceptions}`
- `commerceos.payments.refunds.oldest_unresolved_age_seconds`
- `commerceos.notifications.{accepted,ambiguous,attempts,dead_letter,deduplicated,retries,skipped}`
- `commerceos.worker.{last_success_epoch_seconds,cycles}` (`loop` bounded to 6 scheduler names, `outcome=ok|error`)
- `commerceos.analytics.{last_success_epoch_seconds,aggregation.failures,buckets.aggregated}`
- `commerceos.retention.{last_success_epoch_seconds,failures,idempotency.purged,webhooks.redacted,sessions.purged}`
- `commerceos.exports.jobs.{requested,completed,failed,retried}`
- `commerceos.inventory.{adjustments,low_stock.triggered,reservation.expiry.groups}`

Note: `io.micrometer:micrometer-registry-prometheus` (managed by Spring Boot `4.2.0` BOM) is enabled in `apps/backend/pom.xml`. API exposes `/actuator/prometheus` on internal-only port `8081` (`application-prod.yml`); headless Worker exposes `/healthz` (DB probe + outbox heartbeat freshness) and `/metrics` (Prometheus scrape) on internal-only port `8082`. Neither endpoint is exposed through Caddy or public DNS. External Prometheus/Alertmanager/Sentry delivery remains pending under `MON-01` / `R-07`.

## Log & Error-Tracking Redaction Rules (Mandatory Before Connecting Sentry)

Before connecting Sentry or centralized log shipping (Loki/CloudWatch):

1. Strip `Authorization`, `Cookie`, `Set-Cookie`, `X-CSRF-Token`, `X-Internal-*`, `X-Razorpay-Signature`, `x-api-key`.
2. Scrub request bodies on `/api/v1/auth/**`, `/api/v1/merchant/integrations/**`, `/api/v1/webhooks/**`, `/api/v1/checkout/**`, `/api/v1/account/**`.
3. Never transmit presigned S3 URLs, TOTP secrets, recovery codes, webhook secrets, or customer PII (`email`, `phone`, street address, GSTIN).
4. Verify DPDP data-residency / DPA requirements (`R-05`) before sending events outside India.

## Synthetic Checks (Activation Checklist)

1. `GET https://app.<domain>/` -> `200`, HSTS + CSP headers present.
2. `GET https://app.<domain>/actuator/health` -> **`404`** (must be blocked publicly).
3. `GET https://<storefront-host>/robots.txt` -> `200`.
4. `GET https://<unknown-host>/` -> TLS rejected or `404` neutral page.
5. Internal-only management port `8081` `/actuator/health/readiness` -> `200 UP`.
6. Alert for ClamAV (`clamdcheck.sh`), Redis reachability, S3 `403`/`5xx`, and backup age (`commerceos_backup_last_success_epoch_seconds` pushed by scheduled backup job).
