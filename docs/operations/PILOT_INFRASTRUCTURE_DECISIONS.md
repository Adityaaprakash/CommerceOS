# CommerceOS — Assisted Pilot Blocker Decisions & Infrastructure Checklist (`10P.4A.4` / `10P.4A.5`)

Last updated: `2026-12-28` | Scope: Decision preparation & **`ADR-017` Option B Owner Sequencing Decision (`PHASE_10A0_ROADMAP_DEFERRAL_RECORDED`)** — **no cloud accounts purchased, no vendor selected, no entitlement bypass added, no public deployment performed.**

> **Owner Sequencing Decision (`ADR-017`, `2026-12-28`):** Aditya explicitly approved **Option B** — complete permanent SaaS productization (`Phases 10A–10G`) locally before executing actual production deployment and the Assisted Pilot (`Remaining 10P`). Consequently:
>
> - **`PROV-01`:** Temporary assisted-pilot CLI/API proposals (§3) are superseded by permanent `Phase 10A` self-service provisioning (`PROV-01` remains `BLOCKED` until `10A` passes acceptance).
> - **`ENT-01`:** Temporary `pilot_entitlement_grants` proposals (§4) are superseded by permanent `Phase 10E` runtime entitlement enforcement (`ENT-01` and `FailClosedEntitlementChecker` remain `BLOCKED` / fail-closed until `10E` passes acceptance).
> - **All external infrastructure, provider, legal/CA, and real pilot merchant gates (§6 Items 1–10 & 13–19)** remain required prior to executing `Remaining 10P` and `Phases 11A–11E` (deferred, not waived).

---

## 1. Status Overview of Open Technical Blockers

| ID          | Blocker                                                  | Current Codebase Reality                                                                                                                                                                                                                                                                                         | Resolved Locally in `10P.4A`?                                                                      | Status                                                                     |
| ----------- | -------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------- |
| `EMAIL-01`  | Production `EmailProviderPort` adapter & verified sender | Only `LoggingEmailProviderAdapter` (`local`/`test`) exists; `DefaultAuthEmailDeliveryAdapter` fails closed in `prod` (`AUTH_INFRASTRUCTURE_UNAVAILABLE`) if provider is absent or `delivered=false`                                                                                                              | No — awaits vendor (`R-07`) & domain DNS (`R-01`)                                                  | `BLOCKED` / `PENDING_USER_DECISION`                                        |
| `PROV-01`   | Production operator tenant-provisioning & publish path   | `TenantProvisioningService` (`provisionTenantWithOwner`, `assignInitialOwner`, `publishStorefront`, `updateTenantStatus`) has zero `prod` CLI/REST caller outside `DevDemoTenantSeeder` (`local`)                                                                                                                | Superseded by permanent `Phase 10A` (`ADR-017`); remains open until `10A` passes acceptance        | `BLOCKED` _(scheduled in `10A`)_                                           |
| `ENT-01`    | Fail-closed catalog/media entitlements                   | `FailClosedEntitlementChecker` returns `403` on `max_products`, `max_skus`, `feature_addons_enabled`, and `max_storage_mb` (called by `ProductService`, `VariantService`, `AddonService`, `MediaService`)                                                                                                        | Superseded by permanent `Phase 10E` (`ADR-017`); `FailClosedEntitlementChecker` remains untouched  | `BLOCKED` _(scheduled in `10E`)_                                           |
| `KMS-01`    | Managed cloud KMS envelope-key integration               | `EnvelopeAesGcmCodec` exposes pluggable `KekResolver`; `10P.3` verified local env-var rotation (`kek-v1 -> kek-v2`); zero cloud KMS SDK adapter exists yet                                                                                                                                                       | Local rotation verified; cloud KMS awaits `R-07`                                                   | `PENDING_USER_DECISION`                                                    |
| `CADDY-CVE` | Edge `caddy:2.11.9-alpine` remaining Go stdlib CVEs      | Upgraded from `2.10.2-alpine` (`71 HIGH + 5 CRITICAL`) to `2.11.9-alpine` (`22 HIGH + 0 CRITICAL`, Go `stdlib v1.27.3`; patch target Go `1.27.5`). Merchant SPA moved to `nginx:1.30.9-alpine-slim` (`0` HIGH/CRITICAL)                                                                                          | Partially reduced (`54` CVEs removed); edge image needs upstream rebuild check pre-launch          | `PENDING_EXTERNAL_VERIFICATION` _(upstream release)_                       |
| `MIG-01`    | Deterministic one-shot production migration runner       | `MigrationRunnerMain` (`10P.4A.1`) via `PropertiesLauncher`, role checks, advisory locks, timeout exit `124`                                                                                                                                                                                                     | Yes (`4911317`, CI `52227778300` `5/5`)                                                            | `ENGINEERING_VERIFIED`                                                     |
| `MON-01`    | Internal metrics & worker observability                  | `micrometer-registry-prometheus`, `http.server.requests` histogram buckets (`application-prod.yml`), port-scoped `SecurityConfig`, `WorkerObservabilityServer` `:8082/healthz` + `/metrics`, `promtool`-validated templates (`10P.4A.2`, `10P.4A.5`). External alert delivery/SaaS account remains open (`R-07`) | Internal metrics/probes & alert metric names verified (`2658d0a`, `10P.4A.5`); alert delivery open | `ENGINEERING_VERIFIED` _(internal)_ / `PENDING_USER_DECISION` _(delivery)_ |

---

## 2. `EMAIL-01` — Transactional Email Provider Proposal (`REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`)

### Existing Contract (Already Audited & Fail-Closed)

- **SPI:** `com.commerceos.shared.notification.EmailProviderPort`
  - `EmailDispatchResult send(EmailDispatchRequest request)`
  - `default Optional<EmailDispatchResult> reconcileByIdempotencyKey(String idempotencyKey)`
- **Header-injection protection:** `EmailDispatchRequest` rejects `\r`, `\n`, and `\0` on header-bearing fields and sanitizes `safeVariables` via `SafeMetadataSanitizer`.
- **Fail-closed startup guard (`NotificationStartupValidator`):** Requires 32-byte Base64 `COMMERCEOS_NOTIFICATIONS_HMAC_KEY`, `COMMERCEOS_NOTIFICATIONS_SENDER_VERIFIED=true`, and forbids `.example`/`.test`/`.local` sender domains in `prod`.
- **Auth delivery guard (`DefaultAuthEmailDeliveryAdapter`):** Throws `AUTH_INFRASTRUCTURE_UNAVAILABLE` in `prod` if no `EmailProviderPort` bean exists or `result.delivered()` is `false`.

### Vendor Comparison (Unverified Prices — `QUOTE_REQUIRED`)

| Option                     | Data Residency / Fit                                        | Pros                                                                                          | Cons / Operational Notes                                                                         | Auth & Required Env Keys                                                                                    |
| -------------------------- | ----------------------------------------------------------- | --------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------- |
| **AWS SES (`ap-south-1`)** | Indian region (`ap-south-1` Mumbai); pairs with Option A/B  | Lowest transactional unit cost, IAM role auth (zero static key), SNS bounce/complaint webhook | Sandbox exit approval required (~24–48h); separate AWS SDK SES dependency (`bom.json`)           | IAM Task Role or SMTP/SES credentials, `COMMERCEOS_NOTIFICATIONS_PROVIDER=ses`, `AWS_SES_REGION=ap-south-1` |
| **Resend**                 | US/EU hosted (verify DPDP DPA & cross-border stance `R-05`) | Clean REST API + idempotency key header, quick DX                                             | Free tier capped; confirm DPDP Act cross-border transfer acceptance before live PII              | `RESEND_API_KEY` (Secret Manager), REST webhook signing secret for bounces                                  |
| **SMTP Relay (generic)**   | Depends on relay host (e.g., Zoho ZeptoMail India, Mailgun) | Standard Jakarta Mail starter, vendor-portable                                                | Weak idempotent reconciliation lookup (`reconcileByIdempotencyKey` unsupported); TLS/port config | `SMTP_HOST`, `SMTP_PORT` (`587`/`465`), `SMTP_USERNAME`, `SMTP_PASSWORD` (Secret Manager)                   |

### Mandatory External Steps Before Closing `EMAIL-01`

1. Owner selects vendor (`R-07`) and approves domain (`R-01`), e.g. `mail.<your-domain>` (`ADR-013`).
2. Publish DNS records: **SPF**, **DKIM** (2048-bit), **DMARC** (`p=quarantine` -> `p=reject`), custom `MAIL FROM` return-path, and bounce/complaint suppression handling.
3. Implement the single approved `EmailProviderPort` adapter (`@Profile("prod")`, timeouts, retry classification, zero plaintext token/OTP logging, `idempotencyKey` forwarding).
4. Execute **real** verified test delivery (`verify-email`, `password-reset`, `order-confirmation`), confirm inbox receipt + DKIM/SPF `pass` + bounce handling, and only then set `COMMERCEOS_NOTIFICATIONS_SENDER_VERIFIED=true`.

**Decision Required:** Which email vendor, Indian vs cross-border DPA stance, and exact sending domain (`noreply@mail.<domain>`) are approved?

---

## 3. `PROV-01` — Assisted Pilot Tenant Provisioning & Publish Path

### Gap Analysis

`TenantProvisioningService` already enforces atomic, idempotent, dual-audited lifecycle methods (`provisionTenantWithOwner`, `assignInitialOwner`, `publishStorefront`, `updateTenantStatus`, domain verification, TLS status update), **but** zero production caller exists outside `DevDemoTenantSeeder` (`@Profile("local & !prod & !worker")`). Because neither `BUSINESS_RULES.md`, `SECURITY_ARCHITECTURE.md`, nor `DEVELOPMENT_ROADMAP.md` authorizes an unauthenticated or ad-hoc production bypass (and `ADR-015` forbids weakening security invariants during Assisted Pilot), **no production provisioning entrypoint was added in `10P.4A.4`**.

### Scoped Implementation Options (Do NOT Build Full Phase `10A` Yet)

| Option                                                                     | Design                                                                                                                                                                                                                                                                                                                                                                                                                                                | Security & Audit Posture                                                                                                                                                                  | Effort / Recommendation                                       |
| -------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------- |
| **Option 1 (Recommended for Assisted Pilot): One-shot audited CLI runner** | Parallel to `MigrationRunnerMain` (`TenantProvisioningMain` via `PropertiesLauncher`), invoked strictly inside the private VPC by the owner/operator for `provision`, `assign-owner`, `set-domain-tls`, `publish`, `set-status` (`RESTRICTED`/`SUSPENDED`). Requires explicit `--operator-id` + `--ticket-ref`, logs `ActorType.PLATFORM_OPERATOR` to `platform_audit_logs` + `audit_logs`, never skips `tls_status == ACTIVE` or email verification. | Zero new public HTTP attack surface; reuses `TenantProvisioningService` validation & idempotency (`provision_key`); requires SSH/bastion/SSM IAM access + DB credentials (`app_runtime`). | Small & isolated (~1–2 days once approved)                    |
| **Option 2: Narrow `platform_users` admin REST endpoints**                 | Minimal subset of Phase `10F` (`POST /api/v1/platform/tenants`, `/publish`, `/status`) behind separate `admin.<domain>` origin, `__Host-cos_platform` cookie, mandatory TOTP MFA + step-up MFA, IP allowlist/VPN.                                                                                                                                                                                                                                     | Strongest ongoing multi-operator audit UX, but pulls forward `platform_users` seed/bootstrap + UI/API work before `10F`.                                                                  | Medium (recommended when scaling beyond 1–3 assisted tenants) |

**Never Permitted:** Raw SQL `INSERT INTO tenants` / `UPDATE tenants SET storefront_published = true` in production or weakening `TenantProvisioningService.publishStorefront(...)` TLS checks.

**Decision Required:** Approve **Option 1** (one-shot audited CLI) or **Option 2** (narrow `platform_users` MFA REST endpoints) for Assisted Pilot onboarding.

---

## 4. `ENT-01` — Scoped Assisted-Pilot Entitlement Policy Proposal

### Existing Fail-Closed Enforcement (Unchanged)

`FailClosedEntitlementChecker` remains strictly fail-closed (`403 FORBIDDEN`) on all 4 `CatalogEntitlementPolicy` call sites:

1. `ProductService` -> `requireWithinLimit(tenantId, "max_products", 1)`
2. `VariantService` -> `requireWithinLimit(tenantId, "max_skus", 1)`
3. `AddonService` -> `requireFeatureEnabled(tenantId, "feature_addons_enabled")`
4. `MediaService` -> `requireWithinLimit(tenantId, "max_storage_mb", requestedMb)`

(`V006__plans_entitlements_seed.sql` already seeds 3 provisional plans — `STARTER` `79900` paise, `GROWTH` `149900` paise, `PRO` `299900` paise — with 11 canonical feature codes each, `SELECT`-only for `app_runtime`.)

### Proposed Assisted-Pilot Entitlement Policy (ADR Draft — Zero Bypass)

Do **NOT** add an env-var allow-all toggle or disable `FailClosedEntitlementChecker`. Instead, if approved via signed ADR prior to Phase `10E`:

- **Enrolled Tenants:** Explicit DB-backed `pilot_entitlement_grants` table (global admin table, `SELECT`-only for `app_runtime`, zero self-enrollment) referencing **one canonical `plan_id` from `V006`** (e.g., `STARTER` or `GROWTH` — never unlimited).
- **Allowed Features & Limits (Example: `STARTER` Provisional Row Values from `V006`):**
  - `max_products`: `100`
  - `max_skus`: `500`
  - `max_monthly_orders`: `250` (enforced once `10E` adds order counters)
  - `max_staff_seats`: `2` (enforced once `10E` adds staff checks)
  - `max_storage_mb`: `1024`
  - `feature_addons_enabled`: `true` (`limit_value = 5`)
  - `feature_coupons_enabled`: `true` (`limit_value = 10`)
  - `custom_domain_enabled`: `false` (or `1` if `GROWTH` explicitly approved for pilot merchant custom domain)
- **Granting Authority:** Platform owner (`Aditya`) only, recorded with `granted_by`, `ticket_ref`, `reason`, `effective_from`, `expires_at` (max `90d`, renewable explicitly), and `revoked_at`. Every grant/revoke emits a `platform_audit_logs` record.
- **Expiry & Revocation:** `PilotEntitlementChecker` evaluates `now() BETWEEN effective_from AND expires_at AND revoked_at IS NULL` AND counts actual tenant rows (`products`, `variants`, `media` bytes, `addons`) inside the active tenant transaction under tenant-row lock (`FOR UPDATE`) to prevent race overshoot. Expired or revoked grants immediately fail closed (`403`) on new creations without deleting existing merchant data (`BR-SAAS-03`).
- **Non-Pilot Behavior:** Any tenant without an active, non-expired grant row continues failing closed with `403 FORBIDDEN`.
- **Migration Path to Phase `10E`:** Replace the grant-row lookup with `subscriptions` + `usage_counters` while keeping the exact same `EntitlementChecker` SPI and `CatalogEntitlementPolicy` call sites — zero catalog rewrite required.

**Decision Required:** Approve drafting the signed ADR + Flyway migration (`pilot_entitlement_grants` + `STARTER` vs `GROWTH` pilot cap + max `90d` expiry), or wait for full Phase `10D`/`10E` billing & `usage_counters`.

---

## 5. `KMS-01` & Remaining External Engineering Tasks

| Area                        | What Local Rehearsal Proved (`10P.3`)                                                                                                                                 | Remaining Post-`R-07` Production Implementation Tasks                                                                                                                                                                                                                                                      |
| --------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------- |
| **`KMS-01` Envelope KEKs**  | `EnvelopeAesGcmCodec` (`env:v1:kek-v1:...`) decrypted cleanly after rotating active key to `kek-v2` with `kek-v1` in `previous-master-keys` using env-var Base64 keys | Provision cloud KMS keys (`alias/commerceos-payments-kek`, `shipping`, `auth-mfa`), least-privilege IAM task role (`kms:Decrypt`/`kms:GenerateDataKey`), CloudTrail audit, offline escrow, and optional AWS KMS `KekResolver` adapter (see [KMS_AND_SECRET_MANAGEMENT.md](./KMS_AND_SECRET_MANAGEMENT.md)) |
| **`CADDY-CVE` Edge Proxy**  | Upgraded `caddy` in `compose.prod.yaml` from `2.10.2-alpine` -> `2.11.9-alpine` (`0` CRITICAL, `54` CVEs removed)                                                     | Re-scan `caddy` image before production cutover and upgrade to the first Alpine release built with Go `>= 1.27.5` (clears remaining `22 HIGH` Go stdlib CVEs)                                                                                                                                              |
| **`DEP-01` npm Advisories** | `pnpm audit --audit-level=high` passes (`0` high/critical); `1 low                                                                                                    | 1 moderate` transitive advisories retained                                                                                                                                                                                                                                                                 | Track upstream patches during routine maintenance |
| **`MON-01` Alert Delivery** | Internal Prometheus endpoints (`:8081/actuator/prometheus`, `:8082/metrics`, `:8082/healthz`) and `promtool`-valid rules verified                                     | Select external metrics/error SaaS (e.g., Grafana Cloud India / self-hosted Prometheus+Alertmanager / Sentry w/ PII scrubbing & DPA), configure Slack/email/PagerDuty routing, send test alert & confirm PII redaction                                                                                     |

---

## 6. Owner Infrastructure & Policy Decision Checklist (For Aditya)

> **All monetary figures are unverified directional planning placeholders (`QUOTE_REQUIRED`) — zero vendor commitments made.**

| #   | Decision Item                                    | Recommended Option (Assisted Pilot)                                                  | Decision Needed From Aditya                                                                  | Unverified Est. Cost / Basis         | Status                           |
| --- | ------------------------------------------------ | ------------------------------------------------------------------------------------ | -------------------------------------------------------------------------------------------- | ------------------------------------ | -------------------------------- |
| 1   | **Cloud hosting vendor** (`R-07`)                | AWS (`ap-south-1` Mumbai) Option A (VM + Managed PG/Redis/S3/KMS)                    | Choose vendor (AWS / DigitalOcean `blr1` / Azure Central India / GCP `asia-south1`)          | `QUOTE_REQUIRED`                     | `PENDING_USER_DECISION`          |
| 2   | **Primary Indian region** (`R-07`)               | `ap-south-1` (Mumbai) for DPDP locality & latency                                    | Confirm primary + backup/DR region                                                           | `QUOTE_REQUIRED`                     | `PENDING_USER_DECISION`          |
| 3   | **Maximum monthly pilot budget** (`R-07`)        | Hard cloud billing alarm + budget cap before provisioning                            | Set approved INR/month ceiling (excl. PG/courier fees & GST)                                 | Placeholder `₹8,000–₹25,800/mo`      | `PENDING_USER_DECISION`          |
| 4   | **Managed PostgreSQL 16 + PITR** (`PITR-01`)     | Single-AZ `2 vCPU / 2–4 GiB`, TLS required, `7–14d` PITR                             | Confirm vendor/tier, backup window & `RPO<=1h` / `RTO<=4h`                                   | Placeholder `₹2,500–₹6,500/mo`       | `PENDING_USER_DECISION`          |
| 5   | **Managed Redis 7** (`R-07`)                     | `512 MiB–1 GiB`, private subnet, TLS + AUTH                                          | Managed service vs isolated private VM container (w/ risk sign-off)                          | Placeholder `₹1,200–₹3,000/mo`       | `PENDING_USER_DECISION`          |
| 6   | **Object storage (4 distinct buckets)** (`R-07`) | Private S3 (`quarantine`, `media`, `documents`, `exports`) + versioning              | Confirm provider, lifecycle rules & replication requirement                                  | Placeholder `₹150–₹800/mo`           | `PENDING_USER_DECISION`          |
| 7   | **KMS & Secret Manager** (`KMS-01`)              | AWS KMS + Secrets Manager (`3` CMKs + rotated runtime secrets)                       | Confirm KMS service & offline escrow custody                                                 | Placeholder `₹300–₹1,000/mo`         | `PENDING_USER_DECISION`          |
| 8   | **Compute sizing (incl. ClamAV)** (`R-07`)       | `4 vCPU / 8 GiB` hardened Linux VM (`~2 GiB` reserved for ClamAV)                    | Confirm VM class & separate-host threshold                                                   | Placeholder `₹3,500–₹7,500/mo`       | `PENDING_USER_DECISION`          |
| 9   | **Domain, DNS & TLS** (`R-01`, `TLS-01`)         | Primary domain (`app.`, `api.`, `admin.`, pilot storefront subdomain)                | Trademark check, purchase domain, select DNS/WAF (Cloudflare/Route53)                        | Placeholder `₹100–₹300/mo` amortized | `PENDING_USER_DECISION`          |
| 10  | **Transactional email & sender** (`EMAIL-01`)    | AWS SES `ap-south-1` on `noreply@mail.<domain>`                                      | Select vendor, confirm DNS SPF/DKIM/DMARC & DPDP DPA                                         | Placeholder `₹0–₹1,000/mo`           | `PENDING_USER_DECISION`          |
| 11  | **Tenant provisioning authority** (`PROV-01`)    | Permanent `Phase 10A` self-service provisioning (`ADR-017` Option B approved)        | Superseded by `ADR-017` — implement permanent `10A` (remains `BLOCKED` until `10A` verified) | Engineering (`Phase 10A`)            | `BLOCKED` _(scheduled in `10A`)_ |
| 12  | **Pilot entitlement policy** (`ENT-01`)          | Permanent `Phase 10E` `usage_counters` enforcement (`ADR-017` Option B approved)     | Superseded by `ADR-017` — implement permanent `10E` (tier pricing still subject to `R-02`)   | Engineering (`Phase 10E`)            | `BLOCKED` _(scheduled in `10E`)_ |
| 13  | **Razorpay `TEST`/`LIVE` onboarding** (`R-03`)   | Merchant-owned Razorpay account (`ADR-005`, zero pooled settlement)                  | Pilot merchant completes KYC, supplies `TEST` then `LIVE` creds & webhook                    | Provider MDR/fees                    | `PENDING_EXTERNAL_VERIFICATION`  |
| 14  | **Shiprocket account & fallback terms** (`R-04`) | Merchant-owned Shiprocket + verified manual fallback                                 | Pilot merchant completes onboarding, pickup & `x-api-key` webhook                            | Courier shipping charges             | `PENDING_EXTERNAL_VERIFICATION`  |
| 15  | **Pilot merchant agreement & pricing** (`R-02`)  | `1–3` assisted pilot merchants w/ written MOU                                        | Execute interviews, sign pilot MOU & confirm fee terms                                       | Commercial agreement                 | `PENDING_USER_DECISION`          |
| 16  | **India CA & legal sign-off** (`R-05`)           | Written opinion: GST/HSN/dispatch invoicing, credit notes, `country_of_origin`, DPDP | Engage qualified India CA & legal counsel before `LIVE` orders                               | Professional fee (`QUOTE_REQUIRED`)  | `PENDING_EXTERNAL_VERIFICATION`  |
| 17  | **GitHub `main` branch protection** (`GH-01`)    | Require PR + 5 exact CI checks + block force push                                    | Enable in GitHub Repo Settings (`MAIN_PROTECTED=False` today)                                | `₹0`                                 | `PENDING_USER_DECISION`          |
| 18  | **Manual screen-reader QA** (`A11Y-01` / `G80`)  | NVDA/VoiceOver walkthrough across storefront & merchant checkout/account             | Assign human QA tester & record checklist                                                    | QA time                              | `PENDING_EXTERNAL_VERIFICATION`  |
| 19  | **Monitoring & error alert SaaS** (`MON-01`)     | Prometheus+Alertmanager / Grafana Cloud / Sentry (PII scrubbed)                      | Select provider, confirm DPA & alert contact channels                                        | Placeholder `₹0–₹2,500/mo`           | `PENDING_USER_DECISION`          |
