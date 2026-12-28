# CommerceOS — Production Operational Runbooks (`10P.2`)

Last updated: `2026-12-28` | Companion runbook: [payment-and-refund-runbook.md](./payment-and-refund-runbook.md) (deep Razorpay/COD procedures).

> **Universal Safety Rule:** Never issue blind duplicate provider refunds/shipments, never run `flyway clean` or destructive schema downgrades, never directly edit/delete financial or audit rows in PostgreSQL, and never expose internal ports (`5432`, `6379`, `3310`, `8081`).

---

## 1. Deployment

1. Confirm release SHA passed all `5/5` CI checks and SBOM/Trivy container scans.
2. Confirm external pre-launch gates (`PILOT_EXTERNAL_GATE_REGISTER.md`) are satisfied for the target environment.
3. Take a verified pre-deploy backup (`infrastructure/deployment/pg-backup.sh`).
4. Pull/build immutable tagged images (`commerceos-backend:<sha>`, `commerceos-storefront:<sha>`, `commerceos-merchant-dashboard:<sha>`).
5. Run serialized migration (Runbook §3) **before** replacing `api`/`worker`.
6. Start/roll `api` -> wait for `http://127.0.0.1:8081/actuator/health/readiness` (`200`).
7. Start/roll `worker`, `storefront`, `merchant-dashboard`, `caddy`.
8. Execute Health Verification (Runbook §2) and smoke check.

## 2. Health Verification

- Internal API liveness: `http://127.0.0.1:8081/actuator/health/liveness` (from inside the API container/private network) -> `200 {"status":"UP"}`.
- Internal API readiness: `http://127.0.0.1:8081/actuator/health/readiness` (from inside the API container/private network) -> `200 {"status":"UP"}` (includes `db`; drops to `503` during PostgreSQL outage).
- Internal API metrics: `/actuator/prometheus` and `/actuator/metrics` on internal management port `8081` only (`SecurityConfig` denies them on app port `8080` and Caddy blocks `/actuator*` with `404`); `http.server.requests` histogram buckets are enabled in `application-prod.yml` so `CommerceOsApiHighLatencyP95` evaluates real `p95` data.
- Public negative checks (MUST NOT expose internals):
  - `https://app.<domain>/actuator/health` -> `404`
  - `https://app.<domain>/actuator/prometheus` -> `404`
  - `https://app.<domain>/internal/domains/tls-eligible` -> `404`
  - `https://<store>/api/v1/merchant/settings` -> `404`
- Storefront check: `https://<pilot-store>/robots.txt` -> `200`.
- Merchant SPA check: `https://app.<domain>/` -> `200` with HSTS + CSP headers.
- Worker check: internal `http://127.0.0.1:8082/healthz` -> `200` JSON (verifies DB `SELECT 1` and `outbox` loop heartbeat freshness; returns `503` if DB is down or loop stalls), and internal `/metrics` on port `8082` (Prometheus format).
- ClamAV check: container `clamdcheck.sh` healthy.

## 3. Migration Execution (Serialized)

1. Confirm zero other migration jobs are running.
2. Verify pre-deploy backup completed (`BACKUP_OK` + valid `.sha256`).
3. Run the deterministic one-shot migration job using `migration_owner`: `docker compose -f infrastructure/deployment/compose.prod.yaml --profile migrate run --rm migrate`. It executes `com.commerceos.MigrationRunnerMain` via `PropertiesLauncher` against the authoritative `classpath:db/migration` resources inside the backend JAR (no Spring web listeners, Redis/S3 connections, or worker schedulers). It enforces `migration_owner` least privilege (rejects `app_runtime`, `SUPERUSER`, and `BYPASSRLS` with exit `2`), uses Flyway advisory locks to serialize concurrent runs, bounds execution via `COMMERCEOS_MIGRATION_TIMEOUT_SECONDS` (default `300`, exit `124`), keeps `clean-disabled=true` and `validate-on-migrate=true`, and exits deterministically (`0` success, `1` failure, `2` invalid config/role, `124` timeout).
4. Confirm exit code `0` and verify `SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 5;`.
5. Never run concurrent migrations from multiple replicas.

## 4. Failed Deployment Recovery

1. **Migration failed before app swap:** Leave previous `api`/`worker` running. Inspect `flyway_schema_history` (`success = false`). Do NOT edit historical applied migrations. Fix forward or restore pre-deploy backup into a clean DB if schema was partially corrupted.
2. **Startup validator failed (`prod` fail-closed):** Inspect container logs for missing/invalid env var name (values are never logged). Fix secret/config entry in secret manager and restart.
3. **Healthcheck failed post-swap:** Capture logs/traceId (`docker logs --tail 200`), trigger Application Rollback (§5).

## 5. Application Rollback (Database-Compatible)

1. **Expand-contract rule:** Always confirm the new migration is backward-compatible with the previous image before deploying. If compatible, re-tag/redeploy the previous immutable image SHA (`api`, `worker`, `storefront`, `merchant-dashboard`).
2. **If migration is NOT backward-compatible:** Do **NOT** execute `flyway clean` or destructive `DROP`/`ALTER` rollbacks against production data. Put storefront/merchant ingress into maintenance mode (`503`), assess forward-fix vs. full backup/PITR restoration (§10) with explicit owner sign-off.
3. Re-run Runbook §2 health verification after rollback.

## 6. Secret Rotation

- **Payment/Shipping KEK:** Generate new 32-byte Base64 KEK -> assign new `active-kek-id` (`kek-v2`) -> retain `kek-v1` in `previous-master-keys` -> restart `api` & `worker` -> re-encrypt credentials -> verify health checks -> retire `kek-v1` only after zero DB rows reference it.
- **Webhook secrets:** Rotate in Razorpay/Shiprocket UI & `/payments`/`/shipping`; `24h` grace window accepts prior secret while in-flight events settle.
- **Internal HMAC / Control Token:** Coordinated update in Secret Manager + simultaneous reload of `api`, `storefront` (HMAC), and `caddy` (control token).
- **DB/Redis/S3 credentials:** Use dual-credential window where provider supports it; restart `api` then `worker`; verify readiness.

## 7. Provider Outage

- **Razorpay outage:** Checkout displays payment failure/pending state without charging twice; do not switch modes or bypass `INITIATING` lease. Worker reconciles pending attempts automatically when Razorpay recovers.
- **Shiprocket outage:** Use documented **manual fallback** fulfilment workflow (`OrderDetailPage`) **only** when operation is NOT in `TIMEOUT_AMBIGUOUS` (reconcile read-only first!).
- **Email provider outage:** Outbox preserves jobs durably with retry backoff. After recovery, replay dead-letter items via `/api/v1/platform/operations/outbox/{id}/replay`.
- **ClamAV outage:** Uploads stay quarantined safely (never promoted unscanned). Restart `clamav` container, verify `freshclam` DB & `clamdcheck.sh`, then re-trigger/re-upload.
- **Redis outage:** Sensitive auth/checkout/payment rate limits fail closed (`503`) by design. Prioritize restoring Redis; do NOT flip outage policies to `ALLOW` in `prod`.

## 8. Payment Reconciliation

Refer to the authoritative [payment-and-refund-runbook.md](./payment-and-refund-runbook.md) (§1–§6) for `TIMEOUT_AMBIGUOUS`, `DUPLICATE_EXCESS_CAPTURE`, `ADR-011` late-capture recovery, automatic exception refunds, and `COD` `DUE -> COLLECTED -> RECONCILED` rules.

## 9. Shipping Reconciliation

1. Filter `/orders` or shipment exceptions for `TIMEOUT_AMBIGUOUS`, `DELIVERY_EXCEPTION`, or `RTO_RETURNED`.
2. Trigger read-only reconcile against Shiprocket API before enabling manual fallback (`409` protects against duplicate AWB).
3. On physical RTO receipt, record receipt **without** blind sellable restock; complete inspection (`RESTOCKABLE` vs `QUARANTINE`).

## 10. Backup and Restoration

- **Backup:** Execute `infrastructure/deployment/pg-backup.sh` (custom format + `.sha256` + `pg_restore --list`), write off-host to encrypted storage, update `commerceos_backup_last_success_epoch_seconds`.
- **Restore (Isolated First!):** Always restore into a **clean disposable database** (`TARGET_IS_DISPOSABLE=true infrastructure/deployment/pg-restore-verify.sh`), verify:
  1. SHA-256 matches `.sha256`.
  2. `flyway_schema_history` version & zero failed rows.
  3. `80` `FORCE RLS` tables & `app_runtime` (`rolsuper=false`, `rolbypassrls=false`).
  4. Row counts & financial/inventory invariants (`on_hand >= 0`, `ledger` sums, `refunds <= captured`).
  5. Corresponding S3 bucket versions (`documents`, `media`) & matching KEK versions exist.
  6. Boot application against restored DB and verify `/actuator/health/readiness` (`200`).
- **Production cutover restore:** Requires explicit owner approval, freeze of ingress writes, and post-restore reconciliation of any provider events occurring after the PITR point.

## 11. Incident Escalation

- **SEV-1 (Cross-tenant leak, secret exposure, public DB/Redis, duplicate LIVE charges, extended outage):** Immediate containment (block ingress / revoke creds / suspend tenant if needed), notify Owner (`Aditya`), preserve audit/logs without mutating DB, execute containment & recovery, run blameless post-mortem within `48h`.
- **SEV-2 (Webhook backlog `>10m`, refund exception queue `>0`, ClamAV/Email outage):** Triage within `1h` using Runbooks §7–§9.
- **SEV-3 (Non-critical UI bug, single export retry, low-priority alert):** Log ticket and schedule patch release.
- **DPDP breach notification note (`R-05`):** Assess 72-hour statutory breach-reporting requirement under India DPDP Act/Rules once full enforcement applies.

## 12. Pilot Rollback or Temporary Suspension

1. **Pause new customer orders without blocking existing fulfilment/refunds:** Transition pilot tenant status to `RESTRICTED` via authorized `TenantProvisioningService.updateTenantStatus(...)` (new sales blocked; existing orders, dispatch, COD reconcile, and exception refunds continue!).
2. **Full emergency freeze (security incident):** Transition tenant to `SUSPENDED` or disable public ingress route in Caddy; preserve database, audit logs, and S3 evidence intact for investigation.
3. **Resume:** Only after root cause resolved, `LIVE` provider states reconciled, and explicit owner sign-off recorded.
