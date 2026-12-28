# CommerceOS — Phase 10P Report (Assisted Pilot Engineering Preparation)

Last updated: `2026-12-28` | Scope: **Phase `10P.1`–`10P.4A`** (engineering preparation & isolated local verification only; **zero cloud purchases, zero public deployments, zero real transactions**).

Starting baseline: Milestone III closure commit **`e8e85f2e33450ba6cd405239ea36cb6d12c8655b`** (remote CI **`52104797190`**, **`5/5` passed**).

## Checkpoint Matrix

| Checkpoint | Scope | Commit | Remote CI | Status / Marker |
|---|---|---|---|---|
| **10P.1** | Production-readiness audit, assisted-pilot provisioning & entitlement boundary audit, Indian-region architecture & cost worksheet, external gate & risk registers | `e07013e27e4b64df996568334c9e0b46c192ed55` | `52109282890` (**`5/5` passed**) | `PHASE_10P1_PILOT_READINESS_AUDIT_COMPLETE` |
| **10P.2** | `application-prod.yml`, `StorageStartupValidator` distinct-bucket guard, `merchant-dashboard.Dockerfile`, `compose.prod.yaml`, `Caddyfile`, `.env.prod.example`, env matrix, KMS/monitoring templates & operational runbooks | `ec10b4b8abf797a4fe140e8047a8e671866be122` (`bc23670` + `1d38c80` + `ec10b4b`) | `52115906424` (**`5/5` passed**) | `PHASE_10P2_DEPLOYMENT_ARTIFACTS_VERIFIED` |
| **10P.3** | Isolated production-like deployment rehearsal, integrated smoke tests, logical backup/restore verification, object/key recovery notes, failure/restart/rollback drills | `00fe180a45f4200c6284794643dc02e155b009bd` | `52129503121` (**`5/5` passed**) | `LIVE_10P3_ISOLATED_DEPLOYMENT_REHEARSAL_OK`, `LIVE_10P3_LOGICAL_BACKUP_RESTORE_OK` |
| **10P.4A.1** | Deterministic `MigrationRunnerMain` one-shot runner (`PropertiesLauncher`, role guards, bounded timeout, advisory-lock serialization) | `49113176fddc18cdeefc3c1376a4dc4ac3ee225c` | `52227778300` (**`5/5` passed**) | `LIVE_10P4A1_MIGRATION_RUNNER_OK` |
| **10P.4A.2** | `micrometer-registry-prometheus`, port-scoped `SecurityConfig` metrics rule, `WorkerHeartbeatTracker` + `WorkerObservabilityServer` (`:8082`), `promtool` validation | `2658d0a76447bf11764da863633d8ca1ba9774f5` | `52232515824` (**`5/5` passed**) | `LIVE_10P4A2_PRODUCTION_METRICS_OK` |
| **10P.4A.3** | Production deployment CI coverage (`merchant-dashboard.Dockerfile` -> patched `nginx:1.30.9-alpine-slim` `0` CVEs, `caddy:2.11.9-alpine`, `compose.prod.yaml`, Caddy/Promtool/env hygiene) | `eada48c932de00c451452a27738e2d16289e0a9f` | `52236603896` (**`5/5` passed**) | `PHASE_10P4A3_PRODUCTION_CI_COVERAGE_VERIFIED` |
| **10P.4A.4** | Pilot blocker decision proposals (`EMAIL-01`, `PROV-01`, `ENT-01`, `KMS-01`, `CADDY-CVE`) & owner infrastructure checklist (zero unauthorized bypasses) | `af1f83a38ff49b87b7c302631612eddcf3ab59fb` | `52239716943` (**`5/5` passed**) | `PENDING_USER_DECISION` _(docs prepared)_ |
| **10P.4A.5** | Integrated verification (`MigrationRunnerMain` -> API + Worker + `nginx` SPA + `caddy:2.11.9-alpine`), `application-prod.yml` Prometheus histogram fix, full backend/workspace regression & final decision pack | `72959807c610197f6a8d035d9b75c62bc9a71f2b` | `52252139834` (**`5/5` passed**) | `PHASE_10P4A_ENGINEERING_PREPARATION_VERIFIED` |
| **10A.0 (`ADR-017`)** | Owner-approved deferral of actual production deployment & live Assisted Pilot until `10A`–`10G` local SaaS productization is complete | Pending commit | Pending push | `PHASE_10A0_ROADMAP_DEFERRAL_RECORDED` |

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

## 10P.3 — Isolated Deployment Rehearsal, Backup/Restore & Failure Recovery

Markers: **`LIVE_10P3_ISOLATED_DEPLOYMENT_REHEARSAL_OK`**, **`LIVE_10P3_LOGICAL_BACKUP_RESTORE_OK`** | Evidence: [`docs/evidence/phase-10p/10p3-rehearsal-verification.json`](../docs/evidence/phase-10p/10p3-rehearsal-verification.json) | Script: [`apps/merchant-dashboard/e2e/verify-10p3.mjs`](../apps/merchant-dashboard/e2e/verify-10p3.mjs).

### Real Production Defects Discovered & Fixed During Rehearsal

1. **`compose.prod.yaml` `migrate` profile conflict:** `ExecutionProfileGuard` rejected `prod,worker` with `scheduling-enabled=false`. Fixed `migrate` to use `SPRING_PROFILES_ACTIVE=prod,api`, `SPRING_MAIN_WEB_APPLICATION_TYPE=none`, and `SPRING_MAIN_KEEP_ALIVE=false`.
2. **`migrate` container auto-exit gap (documented for `10P.4`):** `CommerceOsApplication` remains resident on non-daemon pool threads after Flyway (`v061` in `7.235s`) and Hibernate validation finish; use a pinned `flyway` CLI container or add an opt-in exit-after-migrate runner before running `compose --profile migrate run --rm migrate` unattended.
3. **`application-prod.yml` readiness probe blind to PostgreSQL outage:** `/actuator/health/readiness` only checks `readinessState` by default and stayed `200 UP` when PostgreSQL stopped. Added `management.endpoint.health.group.readiness.include: readinessState,db`; verified readiness now drops to **`503`** during PG outage and recovers to **`200 UP`**.
4. **Metrics observation (`MON-01`):** `/actuator/metrics` returned `200` with `0` meters on the idle API node; wire `micrometer-registry-prometheus` / collector checks in `10P.4`.

### Rehearsal Summary (Disposable `cos-10p3-net` Only)

- **Strict `prod` fail-closed boot rejections (`8/8` real packaged JAR boots):** `duplicate-buckets`, `missing-exports-bucket`, `http-s3-endpoint`, `fake-payment-adapter`, `custom-razorpay-url`, `unverified-email-sender`, `direct-host-resolution`, `insecure-auth-cookie`.
- **Edge & Exposure Boundary (`Caddyfile.rehearsal` + hardened `merchant-dashboard` `UID 1001`):** internal `:8081` liveness/readiness `200`; edge `:28088` `/actuator/health` `404`, `/internal/domains/tls-eligible` `404`, `/v3/api-docs` `404`, merchant SPA `/` `200` (`X-Frame-Options: DENY`), `/api/v1/auth/csrf` `200`.
- **Integrated Smoke:** One-shot `migration_owner` Flyway (`061|61|0`, `80` `FORCE RLS`), signed storefront COD order (`ORD-2026-00001`), merchant login + TOTP MFA, `/merchant/orders`, `/merchant/inventory` `200`, cross-tenant forged `X-Tenant-Id` `403`, Razorpay `TEST` credentials encrypted as `env:v1:kek-v1:...`, `POST /test?mode=TEST` `200` (`VERIFIED`), audit log clean, worker `pidof java` alive.
- **Object Storage & KEK Rotation:** All `4` distinct private MinIO buckets (`quarantine`, `media`, `documents`, `exports`) verified put/get/restore SHA-256 match. Restored API booted with `active-kek-id=kek-v2` + `previous-master-keys.kek-v1` decrypted the stored `kek-v1` row cleanly (`200 VERIFIED`).
- **Logical Backup & Restore (`pg-backup.sh` + `pg-restore-verify.sh`):**
  - Backup: `C:\Projects\commerceos-backups\commerceos-10p3-rehearsal-20261227T151453Z.dump` (`726,289` bytes, SHA-256 `417130c0722ad7e4bbd782b134c2f20bbdee4974b8949b8a9b8b22723c4f0a88`).
  - Restore into fresh second disposable PG `16.15`: `13,845 ms` (`2026-12-27T15:15:03.523Z` -> `15:15:17.368Z`).
  - `TARGET_IS_DISPOSABLE=false` refused: `true`. Tampered SHA-256 refused: `true`.
  - `app_runtime` privileges preserved (`true|true`, `rolsuper=false`, `rolbypassrls=false`).
  - Source/restore invariants matched exactly (`061|61|0`, `flywayChecksumHash: 56bc921fc87f8f1f34bf8ee40a108a09`, `forceRls: 80`, `orders: 1`, `stockMovements: 15`, `paymentConnections: 1`, `auditLogs: 26`, `negativeOnHand: 0`, `overCommitted: 0`).
  - Restored API readiness `200 UP`, MFA login succeeded, `ORD-2026-00001` readable.
- **Failure & Rollback Drills:** Razorpay `503` -> HTTP `200` with `validationStatus: "INVALID"` (no crash/corruption); API restart recovered `200 UP`; worker restart `javaAlive: true`; Redis stop -> `/api/v1/auth/login` failed closed **`503`** -> restart **`200`**; PG stop -> readiness dropped to **`503`** -> restart **`200 UP`**; ClamAV port closed (`13319`, `15` demo catalog images only, `0` user uploads; real ClamAV CI-verified); compatible API swap preserved `orders: 1`.
- **Rehearsal Limitations (Pending Real Infrastructure):** Local HTTP rehearsal does NOT prove managed production PostgreSQL PITR (`RPO <= 1h` / `RTO <= 4h`), AWS S3 cross-region replication, cloud KMS IAM policies, `freshclam` production updates, real email delivery, live Razorpay/Shiprocket APIs, public ACME TLS, or merchant pilot sign-off.

## 10P.4A.1 — Deterministic Production Migration Runner

Marker: **`LIVE_10P4A1_MIGRATION_RUNNER_OK`** | Evidence: [`docs/evidence/phase-10p/10p4a1-migration-runner.json`](../docs/evidence/phase-10p/10p4a1-migration-runner.json) | Script: [`apps/merchant-dashboard/e2e/verify-10p4a1.mjs`](../apps/merchant-dashboard/e2e/verify-10p4a1.mjs).

- Implemented [`MigrationRunnerMain.java`](../apps/backend/src/main/java/com/commerceos/MigrationRunnerMain.java) (invoked via Spring Boot `PropertiesLauncher` against the authoritative `classpath:db/migration` inside the backend JAR — zero Spring web server, Redis/S3 clients, or worker schedulers).
- Rejects `app_runtime`, `SUPERUSER`, and `BYPASSRLS` identities (`exit 2`), validates config bounds (`COMMERCEOS_MIGRATION_TIMEOUT_SECONDS` `1..1800` -> watchdog `exit 124`, `COMMERCEOS_MIGRATION_LOCK_RETRY_COUNT` `0..600`), enforces `cleanDisabled(true)`, `baselineOnMigrate(false)`, `validateOnMigrate(true)`, redacts passwords from SLF4J errors, and exits deterministically (`0`, `1`, `2`, `124`).
- Updated `compose.prod.yaml` `migrate` profile to launch `MigrationRunnerMain` with least-privilege migration env vars only (`COMMERCEOS_DB_URL`, `COMMERCEOS_FLYWAY_USER`, `COMMERCEOS_FLYWAY_PASSWORD`, `COMMERCEOS_MIGRATION_TIMEOUT_SECONDS`).
- Verification: `MigrationRunnerMainUnitTests` `3/3`, `ModuleArchitectureTests` `2/2`, Spotless clean, Checkstyle `0`. Live disposable PostgreSQL verification passed fresh `061` (`61` applied, `16,585 ms` Flyway / `21,749 ms` wall), idempotent second run (`0` applied, `2,047 ms` Flyway / `5,707 ms` wall), `61|0|80|false/false|false/false` + runtime DDL denied, all failure exit codes (`1`/`2`/`2`/`2`/`1`, zero password leak), bounded timeout (`10s` -> `exit 124` in `13,310 ms`), concurrent runners (`[0, 0]`, `[0, 61]` applied, `61|0|61`), zero lingering containers, and unchanged persistent DB.

## 10P.4A.2 — Production Metrics & Worker Observability

Marker: **`LIVE_10P4A2_PRODUCTION_METRICS_OK`** | Evidence: [`docs/evidence/phase-10p/10p4a2-metrics-observability.json`](../docs/evidence/phase-10p/10p4a2-metrics-observability.json) | Script: [`apps/merchant-dashboard/e2e/verify-10p4a2.mjs`](../apps/merchant-dashboard/e2e/verify-10p4a2.mjs).

- **Root cause of `10P.3`'s empty `/actuator/metrics`:** `SecurityConfig` only permitted `/actuator/health/**` and fell through to `anyRequest().denyAll()`, returning `401` even on internal management port `8081` (no `names` field in error payload).
- Added Spring-Boot-managed `io.micrometer:micrometer-registry-prometheus` (BOM `1.18.0`, CycloneDX `184 -> 191` components), exposed `health,metrics,prometheus` in `application-prod.yml`, and updated `SecurityConfig` to permit `/actuator/prometheus` and `/actuator/metrics/**` strictly when `req.getLocalPort() == managementPort` (`managementPort != serverPort`).
- Added `com.commerceos.shared.observability.WorkerHeartbeatTracker` (`@NamedInterface("observability")`, bounded 6-loop set, zero tenant/order/customer/email labels) and `WorkerObservabilityServer` (`@Profile("worker")`, internal-only `:8082/healthz` DB `SELECT 1` + outbox heartbeat check and `:8082/metrics` Prometheus scrape); wired all 6 worker schedulers.
- Updated `compose.prod.yaml` (`worker` healthcheck now probes `:8082/healthz`), `infrastructure/monitoring/{prometheus.yml,alerts.yml,README.md}`, and `PRODUCTION_RUNBOOKS.md` §2.
- Verification: `WorkerHeartbeatAndObservabilityUnitTests` `1/1`, `ModuleArchitectureTests` `2/2`, Spotless clean, Checkstyle `0`, `promtool check config` + `promtool check rules` valid. Live disposable stack confirmed `114` API meters, `/actuator/prometheus` `200` on `:8081`, `401` denied on `:8080`, `404` blocked on Caddy edge, worker `/healthz` `200` (all 6 loops live) dropping to `503` on PG stop and recovering to `200`, zero forbidden labels.

## 10P.4A.3 — Production Deployment CI Coverage

Marker: **`PHASE_10P4A3_PRODUCTION_CI_COVERAGE_VERIFIED`**.

- **Pre-scan catch:** Trivy `v0.76.2` flagged **`71 HIGH + 5 CRITICAL`** CVEs in `caddy:2.10.2-alpine` and `22 HIGH` Go stdlib CVEs in `caddy:2.11.9-alpine` (fixed in Go `1.27.5`).
- Switched `infrastructure/docker/merchant-dashboard.Dockerfile` to hardened non-root **`nginx:1.30.9-alpine-slim`** (`UID 1001`, `apk upgrade --no-cache`, `infrastructure/deployment/nginx-merchant-spa.conf`) and removed superseded `Caddyfile.merchant-spa` — verified **`0` HIGH/CRITICAL vulnerabilities**, `UID 1001`, `/healthz` `200:ok`, SPA `/orders` `200`, `Cache-Control: private, no-store`, `X-Frame-Options: DENY` under `cap_drop: [ALL]` + `no-new-privileges:true`.
- Upgraded edge ingress `caddy` in `compose.prod.yaml` from `2.10.2-alpine` to `2.11.9-alpine` (eliminates `54` CVEs: all `5` CRITICAL + `49` HIGH; `22` HIGH Go `stdlib v1.27.3` CVEs remain tracked for upstream Go `1.27.5` rebuild).
- Extended `.github/workflows/ci.yml` (preserving all 5 required jobs and minimal `permissions: contents: read`):
  - `workflow-hygiene`: `.env.prod.example` blank-secret check, `compose.prod.yaml` schema + Python hardening assertions (because Trivy `v0.76.2` skips Compose YAML files with `num=0`), `caddy validate` (`2.11.9-alpine`), `promtool check config`/`rules` (`v2.54.1`), `sh -n` on backup/restore scripts.
  - `security-supply-chain`: builds `merchant-dashboard.Dockerfile`, verifies `UID 1001` + `cap_drop: [ALL]` + `no-new-privileges:true` + `/healthz` + `HEAD /orders` headers, runs Trivy image scan on `commerceos-merchant-dashboard:ci`, emits `sbom-merchant-dashboard-image.cdx.json`.

## 10P.4A.4 — Pilot Blocker Resolution & Decision Preparation

Deliverable: [`docs/operations/PILOT_INFRASTRUCTURE_DECISIONS.md`](../docs/operations/PILOT_INFRASTRUCTURE_DECISIONS.md) (decision docs only — zero unauthorized code bypasses, vendor selection, or cloud spend).

- **`EMAIL-01` (`BLOCKED` / `PENDING_USER_DECISION`):** Audited `EmailProviderPort`, `EmailDispatchRequest`, `NotificationStartupValidator`, and `DefaultAuthEmailDeliveryAdapter` (fails closed in `prod` with `AUTH_INFRASTRUCTURE_UNAVAILABLE` if absent or `delivered=false`). Documented AWS SES (`ap-south-1`), Resend, and generic SMTP relay comparison, DNS SPF/DKIM/DMARC requirements, and bounce handling; preserved `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`.
- **`PROV-01` (`BLOCKED` / `PENDING_USER_DECISION`):** Confirmed zero `prod` caller for `TenantProvisioningService` outside `DevDemoTenantSeeder` (`local`) and zero existing spec authorizing an ad-hoc prod bypass. Proposed Option 1 (one-shot audited `TenantProvisioningMain` CLI) vs Option 2 (narrow `platform_users` MFA admin API subset of `10F`).
- **`ENT-01` (`BLOCKED` / `PENDING_USER_DECISION`):** Left `FailClosedEntitlementChecker` unchanged (`403` across `ProductService`, `VariantService`, `AddonService`, `MediaService`). Proposed signed ADR + DB-backed `pilot_entitlement_grants` mapped strictly to `V006` provisional `STARTER`/`GROWTH` limits (`<=90d`, audited, row-locked counts, non-pilot tenants strictly `403`, clean migration path to Phase `10E`).
- **`KMS-01` & `CADDY-CVE`:** Separated verified `10P.3` local env-var KEK rotation from post-`R-07` cloud KMS IAM/`KekResolver` tasks, and documented `caddy:2.11.9-alpine` remaining `22 HIGH` Go `stdlib v1.27.3` CVE tracking (target Go `1.27.5` rebuild).

## 10P.4A.5 — Integrated Verification & Production-Readiness Sign-Off

Markers: **`LIVE_10P4A5_INTEGRATED_STACK_OK`**, **`PHASE_10P4A_ENGINEERING_PREPARATION_VERIFIED`** | Evidence: [`docs/evidence/phase-10p/10p4a5-integrated-verification.json`](../docs/evidence/phase-10p/10p4a5-integrated-verification.json) | Script: [`apps/merchant-dashboard/e2e/verify-10p4a5.mjs`](../apps/merchant-dashboard/e2e/verify-10p4a5.mjs).

- **Real defect caught & fixed:** Live scrape check failed on missing `http_server_requests_seconds_bucket`, which would have caused `CommerceOsApiHighLatencyP95` in `alerts.yml` to evaluate empty in production. Added `management.metrics.distribution.percentiles-histogram."[http.server.requests]": true` to [`application-prod.yml`](../apps/backend/src/main/resources/application-prod.yml) (pure LF) and verified all **8** always-emitted alert metrics live across API + Worker scrapes.
- **Integrated stack smoke (`cos-10p4a5-net`):** `MigrationRunnerMain` exited `0` (`14,170 ms`, `061|61|0`, `80` `FORCE RLS`, `app_runtime|false|false`); API liveness/readiness `200`, `:8081/actuator/prometheus` `200`, `:8080/actuator/prometheus` `401`; Worker `:8082/healthz` `200 UP` (all **6** loops live), `:8082/metrics` `200`; zero forbidden PII/high-cardinality labels; Caddy `2.11.9-alpine` blocked all **5** internal paths (`404`) and proxied `/api/v1/auth/csrf` (`200`); hardened merchant SPA (`nginx/1.30.9`) ran `UID 1001` under `cap_drop: [ALL]` + `no-new-privileges:true` (`/orders` `HEAD` `200`, `X-Frame-Options: DENY`, `Cache-Control: private, no-store`).
- **Final regression totals:**
  - Backend `mvnw clean verify`: **`699/699` tests** across **`133` Surefire suites**, `0` failures/errors/skipped, Spotless clean (`8` format + `909` Java), Checkstyle **`0` violations**, CycloneDX BOM `1.5` (`191` components), JAR `105,051,364` bytes.
  - Workspace Vitest: **`427/427` tests** across **`96` files** (`api-client` `8/1`, `ui` `5/1`, `validation` `7/1`, `merchant-dashboard` `169/38`, `platform-admin` `1/1`, `storefront` `237/54`).
  - TypeScript `6/6`, ESLint `0` errors/warnings, Prettier clean, peer check clean, production builds `6/6`, `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate` preserved).
- **Persistent DB & external backups preserved:** `061|61|0`, `80` `FORCE RLS`, `app_runtime|false|false`, `2|12|0|0|0`; all 4 files in `C:\Projects\commerceos-backups\` intact (rehearsal dump SHA-256 `417130c0722ad7e4bbd782b134c2f20bbdee4974b8949b8a9b8b22723c4f0a88`).
- **Actual production deployment NOT performed.** Phase `10P.4` live provisioning/launch remains blocked on owner decisions (`PILOT_INFRASTRUCTURE_DECISIONS.md`) and external gates (`PILOT_EXTERNAL_GATE_REGISTER.md`).

### Persistent Database Baseline Captured (Read-Only)

- Flyway: **`V061`** (`61` successful, `0` failed), `80` `FORCE RLS` tables, `app_runtime`: `rolsuper=false`, `rolbypassrls=false`.
- Rows: `tenants=2`, `products=12`, `orders=0`, `merchantUsers=0`, `memberships=0`.
- External backups intact (`C:\Projects\commerceos-backups\`):
  - `commerceos-pre-7d6-v055-20261216.sql` (`1,001,642` bytes)
  - `commerceos-pre-7e6-v059-20261217.sql` (`537,525` bytes)
