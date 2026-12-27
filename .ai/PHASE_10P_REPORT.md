# CommerceOS — Phase 10P Report (Assisted Pilot Engineering Preparation)

Last updated: `2026-12-27` | Scope: **Phase `10P.1`–`10P.3`** (engineering preparation & isolated local verification only; **zero cloud purchases, zero public deployments, zero real transactions**).

Starting baseline: Milestone III closure commit **`e8e85f2e33450ba6cd405239ea36cb6d12c8655b`** (remote CI **`52104797190`**, **`5/5` passed**).

## Checkpoint Matrix

| Checkpoint | Scope | Commit | Remote CI | Status / Marker |
|---|---|---|---|---|
| **10P.1** | Production-readiness audit, assisted-pilot provisioning & entitlement boundary audit, Indian-region architecture & cost worksheet, external gate & risk registers | Pending commit | Pending push | `PHASE_10P1_PILOT_READINESS_AUDIT_COMPLETE` |
| **10P.2** | `application-prod.yml`, `StorageStartupValidator` distinct-bucket guard, `merchant-dashboard.Dockerfile`, `compose.prod.yaml`, `Caddyfile`, `.env.prod.example`, env matrix, KMS/monitoring templates & operational runbooks | Not started | — | Pending `10P.1` CI `5/5` |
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

### Persistent Database Baseline Captured (Read-Only)

- Flyway: **`V061`** (`61` successful, `0` failed), `80` `FORCE RLS` tables, `app_runtime`: `rolsuper=false`, `rolbypassrls=false`.
- Rows: `tenants=2`, `products=12`, `orders=0`, `merchantUsers=0`, `memberships=0`.
- External backups intact (`C:\Projects\commerceos-backups\`):
  - `commerceos-pre-7d6-v055-20261216.sql` (`1,001,642` bytes)
  - `commerceos-pre-7e6-v059-20261217.sql` (`537,525` bytes)
