# CommerceOS — Phase 10P Report (Assisted Pilot Engineering Preparation)

Last updated: `2026-12-27` | Scope: **Phase `10P.1`–`10P.3`** (engineering preparation & isolated local verification only; **zero cloud purchases, zero public deployments, zero real transactions**).

Starting baseline: Milestone III closure commit **`e8e85f2e33450ba6cd405239ea36cb6d12c8655b`** (remote CI **`52104797190`**, **`5/5` passed**).

## Checkpoint Matrix

| Checkpoint | Scope | Commit | Remote CI | Status / Marker |
|---|---|---|---|---|
| **10P.1** | Production-readiness audit, assisted-pilot provisioning & entitlement boundary audit, Indian-region architecture & cost worksheet, external gate & risk registers | `e07013e27e4b64df996568334c9e0b46c192ed55` | `52109282890` (**`5/5` passed**) | `PHASE_10P1_PILOT_READINESS_AUDIT_COMPLETE` |
| **10P.2** | `application-prod.yml`, `StorageStartupValidator` distinct-bucket guard, `merchant-dashboard.Dockerfile`, `compose.prod.yaml`, `Caddyfile`, `.env.prod.example`, env matrix, KMS/monitoring templates & operational runbooks | Pending commit | Pending push | `PHASE_10P2_DEPLOYMENT_ARTIFACTS_VERIFIED` |
| **10P.3** | Isolated production-like deployment rehearsal, integrated smoke tests, logical backup/restore verification, object/key recovery notes, failure/restart/rollback drills | Not started | — | Pending `10P.2` CI `5/5` |

## 10P.1 — Production Readiness & Pilot Architecture Summary

### Key Genuine Gaps Identified (From Direct Source Audit)

1. **No `application-prod.yml`** — production defaults, `management.server.port=8081`, Redis TLS, explicit 4 distinct S3 buckets, and `spring.flyway.enabled=false` runtime safety are not packaged yet (scheduled for **`10P.2`**).
2. **`StorageProperties` / `StorageStartupValidator` bucket collapse risk** — `application.yml:213-214` defaults `documents-bucket` and `exports-bucket` to `quarantine-bucket` when unset, and `StorageStartupValidator` only checks `quarantine != media` (scheduled for narrow fix + test in **`10P.2`**).
3. **No production `EmailProviderPort` adapter (`EMAIL-01` — `BLOCKED`)** — only `LoggingEmailProviderAdapter` (`@Profile({"local & !prod", "test & !prod"})`) exists; real SES/Resend/SMTP adapter awaits `R-07` vendor selection & `R-01` domain DNS verification.
4. **No prod operator entrypoint for `TenantProvisioningService` (`PROV-01` — `BLOCKED`)** — `provisionTenantWithOwner(...)` and `publishStorefront(...)` are only called by `DevDemoTenantSeeder` (`local`); an audited operator CLI/API is required in `10P.4` (without building full Phase `10A`).
5. **`FailClosedEntitlementChecker` blocks merchant catalog mutations (`ENT-01` — `BLOCKED`)** — returns `403` on product/variant/addon/media creation until an authorized pilot-scoped entitlement ADR or Phase `10E` runtime `usage_counters` exists.
6. **Missing deployment/proxy/monitoring assets** — no `merchant-dashboard.Dockerfile`, `compose.prod.yaml`, `Caddyfile`, `.env.prod.example`, or `infrastructure/monitoring/` rules yet (scheduled for **`10P.2`**).
7. **No cloud KMS SDK adapter yet** — `EnvelopeAesGcmCodec` exposes a clean `KekResolver` interface, currently fed by Base64 env-var AES-256 KEKs pending `R-07` KMS selection.
8. **Worker HTTP health probe absent** — `application-worker.yml` runs `web-application-type: none`; requires process/heartbeat/log observability and Prometheus/metrics strategy documented in **`10P.2`**.

### Deliverables Created in 10P.1

- [PILOT_READINESS.md](../docs/operations/PILOT_READINESS.md) — 18-capability inventory, assisted-pilot provisioning & entitlement audit, 16-entry production risk register.
- [PILOT_DEPLOYMENT_ARCHITECTURE.md](../docs/operations/PILOT_DEPLOYMENT_ARCHITECTURE.md) — Indian-region topology, Mermaid diagram, public/private network isolation, options analysis, quote-required monthly cost estimation worksheet, scaling path.
- [PILOT_EXTERNAL_GATE_REGISTER.md](../docs/operations/PILOT_EXTERNAL_GATE_REGISTER.md) — 18-item external gate register (`R-01`–`R-05`, `R-07`, `EMAIL-01`, `PROV-01`, `ENT-01`, `TLS-01`, `PITR-01`, `A11Y-01`, `GH-01`, `DEP-01`, `KMS-01`, `MON-01`, `CODE-01`, `WEB-01`).
- [PHASE_10P_RESUME.md](./PHASE_10P_RESUME.md) — live interruption-recovery record.
- Stamped verified Milestone III closure CI (`e8e85f2e33450ba6cd405239ea36cb6d12c8655b` / `52104797190` `5/5`) into [CURRENT_STATE.md](./CURRENT_STATE.md) and [MILESTONE_III_SIGNOFF.md](./MILESTONE_III_SIGNOFF.md).

## 10P.2 — Production Deployment Artifacts & Operational Configuration (`PHASE_10P2_DEPLOYMENT_ARTIFACTS_VERIFIED`)

### Code & Artifact Changes

- **`apps/backend/src/main/resources/application-prod.yml`** — dedicated `prod` profile (`management.server.port: 8081`, `health,metrics` JSON with `show-details: never`, `spring.flyway.enabled: false`, `spring.data.redis.ssl.enabled: true`, `server.forward-headers-strategy: none`, `structured.format.console: logstash`, fail-closed rate limits, fake adapters & custom URLs disabled, explicit non-fallback S3 buckets).
- **`StorageStartupValidator.java`** — enforces all **4** buckets (`quarantine`, `media`, `documents`, `exports`) are non-blank and strictly distinct in `prod`, alongside HTTPS endpoint and ClamAV port checks.
- **`ProductionConfigValidationUnitTests.java`** — verifies storage, payment, shipping, notification, tenancy, and auth fail-closed `prod` invariants (`3/3` passed; `ModuleArchitectureTests` `2/2` passed; Spotless clean; `0` Checkstyle violations).
- **`infrastructure/docker/merchant-dashboard.Dockerfile` & `Caddyfile.merchant-spa`** — multi-stage `node:22.18.0-alpine` -> `caddy:2.10.2-alpine` (`UID 1001`, `/healthz`, `immutable` assets, `private, no-store` SPA fallback). **Hardening fix discovered during live verification:** stripped `cap_net_bind_service` file capabilities from `/usr/bin/caddy` so `UID 1001` executes cleanly under `cap_drop: [ALL]` + `no-new-privileges:true` (`MERCHANT_IMG_UID=1001`, `HEALTHZ=200:ok`, `SPA_FALLBACK=200`, `XFO=DENY`).
- **`infrastructure/deployment/Caddyfile` & `Caddyfile.rehearsal`** — production ingress template with loopback-only `http://127.0.0.1:8082` `on_demand_tls` `ask` shim injecting `X-Internal-Control-Token` (preserving `TenancySecurityConfigurer` fail-closed auth without exposing `/internal/**`), strict header stripping, blocked `/actuator*`/`/internal*`, and HTTP-only rehearsal config (`caddy validate` passed on all 3 Caddyfiles).
- **`infrastructure/deployment/compose.prod.yaml` & `.env.prod.example`** — placeholder-only reference topology (`migrate` one-shot profile, `api`, `worker` with `pidof java` healthcheck, `storefront`, `merchant-dashboard`, `clamav`, `caddy`, `internal_net` internal-only, `cap_drop: [ALL]`, `no-new-privileges:true`; `docker compose config --quiet` passed).
- **`infrastructure/deployment/pg-backup.sh` & `pg-restore-verify.sh`** — LF-verified logical backup/restore helpers (custom-format `pg_dump`, SHA-256 checksum, `pg_restore --list`, `TARGET_IS_DISPOSABLE=true` safety guard; preserves `GRANT`/`REVOKE` privileges by default for `app_runtime`).
- **`infrastructure/monitoring/{prometheus.yml,alerts.yml,README.md}`** — alert/scrape templates & redaction policy (`micrometer-registry-prometheus` noted honestly as deferred to `10P.4`).
- **Operational Docs:** [ENV_VARIABLE_MATRIX.md](../docs/operations/ENV_VARIABLE_MATRIX.md), [KMS_AND_SECRET_MANAGEMENT.md](../docs/operations/KMS_AND_SECRET_MANAGEMENT.md), [POSTGRESQL_REDIS_STORAGE_POLICY.md](../docs/operations/POSTGRESQL_REDIS_STORAGE_POLICY.md), [PRODUCTION_RUNBOOKS.md](../docs/operations/PRODUCTION_RUNBOOKS.md) (12 operational runbooks).

### Note on `.github/workflows/ci.yml`

`ci.yml` was kept unchanged in `10P.2` because `actionlint` and `trivy` are not installed locally on this Windows workstation; adding `merchant-dashboard.Dockerfile` and `compose.prod.yaml` to the CI security job can be done cleanly once those validators are verified locally or in a dedicated PR/commit.

### Persistent Database Baseline Captured (Read-Only)

- Flyway: **`V061`** (`61` successful, `0` failed), `80` `FORCE RLS` tables, `app_runtime`: `rolsuper=false`, `rolbypassrls=false`.
- Rows: `tenants=2`, `products=12`, `orders=0`, `merchantUsers=0`, `memberships=0`.
- External backups intact (`C:\Projects\commerceos-backups\`):
  - `commerceos-pre-7d6-v055-20261216.sql` (`1,001,642` bytes)
  - `commerceos-pre-7e6-v059-20261217.sql` (`537,525` bytes)
