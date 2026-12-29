# CommerceOS — Phase 10A Report (Self-Service Onboarding & Atomic Provisioning)

Last updated: `2026-12-28` | Scope: **Phase `10A.0`–`10A.3`** (Formal roadmap deferral ADR + backend self-service signup, verified identity ownership, atomic tenant provisioning, trial initialization & onboarding state; **frontend UI deferred to `10A.4`, actual production deployment NOT performed**).

Starting baseline: Phase `10P.4A` closure commit **`72959807c610197f6a8d035d9b75c62bc9a71f2b`** (remote CI **`52252139834`**, **`5/5` passed**; `699/699` backend tests across `133` suites; `427/427` Vitest across `96` files; Flyway `V061`, `61/61` applied, `0` failed, `80` `FORCE RLS` tables).

## Checkpoint Matrix

| Checkpoint | Scope                                                                             | Commit                                     | Remote CI             | Status / Marker                                 |
| ---------- | --------------------------------------------------------------------------------- | ------------------------------------------ | --------------------- | ----------------------------------------------- |
| **10A.0**  | Formal roadmap revision & Assisted Pilot deferral (`ADR-017`)                     | `0a74940fb4f8d58a807229b7ea038980a37ed370` | `52258030391` (`5/5`) | `PHASE_10A0_ROADMAP_DEFERRAL_RECORDED`          |
| **10A.1**  | Self-service merchant signup contracts, validation & verified identity foundation | `2b13562edcf7e7feaf2b6e328ffee7c596070260` | `52310374832` (`5/5`) | `PHASE_10A1_SIGNUP_IDENTITY_FOUNDATION_VERIFIED` |
| **10A.2**  | Atomic tenant provisioning, permanent subdomain reservation & `OWNER` membership  | Pending commit                             | Pending push          | `PHASE_10A2_ATOMIC_TENANT_PROVISIONING_VERIFIED` |
| **10A.3**  | Trial initialization, onboarding persistence, idempotency & concurrency           | Not started                                | —                     | Pending                                         |

---

## 10A.0 — Formal Roadmap Revision & Assisted Pilot Deferral (`PHASE_10A0_ROADMAP_DEFERRAL_RECORDED`)

### Decision Recorded (`ADR-017`)

Recorded **`ADR-017: Defer Assisted Pilot Production Validation Until SaaS Productization Is Complete`** in [`ARCHITECTURE_DECISIONS.md`](./ARCHITECTURE_DECISIONS.md) (commit **`0a74940fb4f8d58a807229b7ea038980a37ed370`**, CI **`52258030391`**, **`5/5` passed**):

- **Owner approval:** Aditya approved **Option B** — complete permanent SaaS productization (`10A–10G`) locally before executing actual production infrastructure provisioning and the live Assisted Pilot (`Remaining 10P`).
- **Approved execution order:** `Milestones 0–III` -> `10P.1–10P.4A` engineering preparation -> `10A` -> `10B` -> `10C` -> `10D` -> `10E` -> `10F` -> `10G` -> `Remaining 10P` (authorized production deployment & live Assisted Pilot) -> `11A–11E` (hardening & Commercial v1 release).
- **Preserved gates:** Every Phase `10P` exit criterion (Indian-region deployment, managed PostgreSQL PITR `RPO <= 1h` / `RTO <= 4h`, real Razorpay/Shiprocket/email verification, India CA/legal review `R-05`, `>= 1` real pilot merchant completing live sale, dispatch invoice, and refund/exception rehearsal) and every Commercial v1 checklist item remain mandatory before `11E`.

### Honest Blocker Reclassification

| Blocker                                    | Revised Treatment (`ADR-017`)                                                                                                                                            | Current Status                         |
| ------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | -------------------------------------- |
| **`PROV-01`**                              | Permanent resolution scheduled in `Phase 10A` (replaces temporary pilot CLI/API; **not marked resolved** until `10A` passes acceptance)                                  | `BLOCKED` _(scheduled in `10A`)_       |
| **`ENT-01`**                               | Permanent resolution scheduled in `Phase 10E` (replaces temporary `pilot_entitlement_grants`; `FailClosedEntitlementChecker` remains fail-closed until `10E` acceptance) | `BLOCKED` _(scheduled in `10E`)_       |
| **`EMAIL-01`**                             | Production email provider selection (`R-07`), DNS SPF/DKIM/DMARC (`R-01`), and production `EmailProviderPort` adapter remain required                                    | `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING` |
| **`KMS-01`**                               | Local env-var KEK rotation verified in `10P.3`; actual production cloud KMS integration pending `R-07`                                                                   | `PENDING_USER_ACTION`                  |
| **`TLS-01`**                               | Custom domain/TLS engineering scheduled in `Phase 10C`; real production DNS & CA TLS activation pending `R-01`/`R-07`                                                    | `PENDING_USER_ACTION`                  |
| **`PITR-01`**                              | Local logical backup/restore verified in `10P.3`; actual managed production PostgreSQL PITR restore evidence pending `R-07`                                              | `PENDING_EXTERNAL_VERIFICATION`        |
| **`MON-01`**                               | Internal Prometheus/worker endpoints & latency histograms verified in `10P.4A`; external alert delivery pending account/DPA selection                                    | `PENDING_USER_DECISION`                |
| **`CADDY-CVE`**                            | `22 HIGH` Go `stdlib v1.27.3` CVEs (`0` CRITICAL) in `caddy:2.11.9-alpine` tracked for upstream Go `>= 1.27.5` rebuild                                                   | `PENDING_EXTERNAL_VERIFICATION`        |
| **Actual pilot merchant (`R-02` / `10P`)** | Deferred until after `10G`, **never waived**; mandatory prerequisite for `11A–11E`                                                                                       | `PENDING_USER_ACTION`                  |

---

## Recovered Existing-Capability Contract Matrix (`identity`, `tenancy`, `storefront`, `platformops`)

| Capability               | Existing Implementation                                                       | Current Behavior                                                                                         | Missing `10A` Requirement                                                                       |
| ------------------------ | ----------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| Merchant identity pool   | `AuthController`, `AuthService`, `IdentityJdbcRepository`, `V003`             | Separate `merchant_users`, `merchant_sessions`, `merchant_verification_tokens`; Argon2id (`12–128` char) | Public signup facade in `identity.application` + signup intent persistence (`10A.1`)            |
| Email verification       | `POST /api/v1/auth/verify-email`, `/verify-email/resend`                      | Single-use SHA-256 tokens (`24h` TTL), replay/expiry rejection, non-enumerating resend                   | Upfront `assertDeliveryReady()` fail-closed check before signup DB writes (`10A.1`)             |
| Platform route security  | `IdentityAuthFilter`, `IdentitySecurityConfigurer`, `TenancySecurityConfigurer` | All `/api/v1/platform/**` previously forced `PLATFORM` audience + authenticated + MFA                    | Narrow carve-out routing `/api/v1/platform/signup{,/**}` to `MERCHANT` audience (`10A.1`)       |
| Rate limiting            | `RedisAuthRateLimiter`                                                        | Redis Lua fixed-window limits, `FAIL_CLOSED` `503` on Redis outage                                       | `Action.SIGNUP` IP + per-account limits (`10A.1`)                                               |
| Tenant provisioning      | `TenantProvisioningService`, `TenancyJdbcRepository`, `V005`                  | Atomic TX: `tenants`, `reserved_subdomains`, `tenant_domains`, `tenant_settings`, `onboarding_states`, `OWNER` | Public ownership-verified `POST /api/v1/platform/signup/provision` (`10A.2`)                    |
| Storefront defaults      | `StorefrontProvisioningInitializer` (`@EventListener`)                        | Synchronous `TenantProvisionedEvent` listener creating unpublished `EDITORIAL_DEFAULT` storefront        | Reuse automatically inside `10A.2` provisioning TX                                              |
| Trial / plans            | `V006` (`plans`, `entitlements`), `PlanCatalogService`                        | Seeded `STARTER`/`GROWTH`/`PRO` v1 (`Provisional` pricing under `R-02`), no `subscriptions` table yet    | `V063` `subscriptions` (`FORCE RLS`) + `TrialProvisioningInitializer` (`10A.3`)                 |
| Onboarding & entitlement | `MerchantOnboardingService` (`9G.5`), `FailClosedEntitlementChecker`          | Live-computed checklist; `FailClosedEntitlementChecker` returns `403` (`BLOCKED_BY_PENDING_PHASE_10E`)   | Preserve fail-closed checker; verify fresh signup reports all prerequisites incomplete (`10A.3`) |

---

## 10A.1 — Self-Service Merchant Signup & Verified Identity Foundation (`PHASE_10A1_SIGNUP_IDENTITY_FOUNDATION_VERIFIED`)

### Implemented Changes

- **Schema (`V062__self_service_merchant_signup.sql`, pure LF):**
  - Added global pre-tenant table `public.merchant_signup_intents` (`id`, `merchant_user_id`, `normalized_subdomain`, `store_display_name`, `terms_accepted_at`, `signup_key_hash`, `status`, `provisioned_tenant_id`, `expires_at`, `created_at`, `updated_at`) with format/expiry/completed-tenant `CHECK` constraints, `UNIQUE (signup_key_hash)`, indexes, and least-privilege grants (`REVOKE ALL FROM PUBLIC`; `SELECT, INSERT, UPDATE` only to `app_runtime`). Zero subdomains are reserved prior to email verification.
  - Added nullable `actor_user_id uuid NULL REFERENCES public.merchant_users(id)` to `public.platform_idempotency_records` (stays `NULL` on anonymous `SELF_SERVICE_SIGNUP` rows to avoid leaking account linkage).
- **Identity & security boundary (`identity`):**
  - `IdentityAuthFilter`: routes `/api/v1/platform/signup` and `/api/v1/platform/signup/**` to `AuthAudience.MERCHANT`, exempts them from `requiresAuthenticatedSession` and `assertCompletedPlatformMfa` while keeping all other `/api/v1/platform/**` routes strictly `PLATFORM` + authenticated + MFA.
  - `MerchantSignupIdentityService`: clean `identity.application` facade (`@ConditionalOnWebApplication(SERVLET)`) enforcing upfront email/origin readiness checks, `RedisAuthRateLimiter.Action.SIGNUP` IP + per-account limits, `EmailNormalizer`, merchant `12–128` char Argon2id hashing outside DB transactions, non-mutating duplicate handling, and post-commit email dispatch.
  - `AuthEmailDeliveryPort` / `DefaultAuthEmailDeliveryAdapter`: added `assertDeliveryReady()` so missing `EmailProviderPort` fails closed with `503 AUTH_INFRASTRUCTURE_UNAVAILABLE` uniformly before any DB write (`EMAIL-01` / `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING` preserved; `LoggingEmailProviderAdapter` remains strictly forbidden in `prod`).
- **Tenancy signup contract (`tenancy`):**
  - `SelfServiceSignupController` (`POST /api/v1/platform/signup` -> `202 Accepted` with `Cache-Control: no-store, private`, `Referrer-Policy: no-referrer`, `@ApiResponse(responseCode = "202")`), `SelfServiceSignupDtos`, `SelfServiceSignupService`, `TenancySecurityConfigurer` (`permitAll()` strictly for `POST /api/v1/platform/signup`), and `TenancyJdbcRepository` (`insertSignupIntent` + `actor_user_id`-aware idempotency overloads).
  - Global Jackson `fail-on-unknown-properties: true` rejects client-supplied privileged fields (`role`, `extraPermissions`, `tenantId`, `trialDays`, `entitlements`, `subscriptionState`, `storefrontPublished`, `verified`, `mfaEnabled`, `planCode`) with `400 MALFORMED_REQUEST`.
  - Pre-tenant idempotency (`SELF_SERVICE_SIGNUP` / `MERCHANT_SIGNUP`) uses nested keyed `HmacSHA256` (`commerceos.tenancy.internal-hmac-secret`) over canonical fields including password digest, rejecting conflicting payload/password replays with `409 IDEMPOTENCY_CONFLICT` without storing reversible credentials or user/intent IDs.
  - NFC Unicode normalization and control/BiDi/FORMAT character rejection on `ownerDisplayName` and `storeDisplayName`; visible ASCII `1–128` char validation on `Idempotency-Key`; explicit `termsAccepted == true`; `SubdomainPolicy` + existing tenant/reservation collision rejection (`409 CONFLICT`).
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `packages/api-client/src/generated/*` (`202: SelfServiceSignupAcceptedResponse`) and exported `SelfServiceSignupRequest` and `SelfServiceSignupAcceptedResponse` from `packages/api-client/src/index.ts`.
- **Updated existing migration/isolation suites:** `PostgresRolesAndFlywayIntegrationTest` (`60` upgrades from `V002`, target `"062"`, `62` applied, `merchant_signup_intents` least-privilege checks), `PopulatedV042ToV043UpgradeIntegrationTest` (`62` applied, `"062"` key), and `IsolationTestSupport` truncation order.

### Verification Evidence (`10A.1`)

- **Targeted suites:** `SelfServiceSignupValidationUnitTests` (`20/20`), `SelfServiceSignupIntegrationTests` (`17/17`), plus `ModuleArchitectureTests`, `AuthPoolSessionCsrfIntegrationTests`, `AuthServletHttpIntegrationTest`, `PostgresRolesAndFlywayIntegrationTest`, `PopulatedV042ToV043UpgradeIntegrationTest` (`39/39`) — **`56/56` passed**; `OpenApiContractSyncTest` `1/1` (`pnpm openapi:generate` exit `0`).
- **Full backend regression (`mvnw clean verify`):** **`736/736` tests across `135` Surefire suites** (`0` failures, `0` errors, `0` skipped; `+37` net new tests over `699/699`), `Spotless` clean (`915` Java + `8` format files), `Checkstyle` `0` violations, `CycloneDX` `191` components, packaged JAR `105,073,095` bytes.
- **Sequential workspace gates:** `pnpm format:check` passed, `pnpm typecheck` `6/6`, `pnpm lint` `0` errors/warnings, `pnpm -r --workspace-concurrency=1 test` **`427/427` Vitest across `96` files**, `pnpm build` `6/6`, `pnpm audit --audit-level=high` exit `0` (`1 low | 1 moderate`, `0` high/critical), `git diff --check` clean.
- **Persistent DB preservation:** Compose `commerceos-postgres` verified untouched at **`061|61|0`** with **`80` `FORCE RLS` tables** (all `V062` tests ran solely on disposable Testcontainers PostgreSQL).
- **Acceptance coverage (`10A-001`–`10A-018`):** valid non-enumerating `202` signup, no pre-verification subdomain reservation/tenant creation, login blocked until verification, single-use `/api/v1/auth/verify-email` + replay rejection + expiry/resend, merchant/platform pool separation, existing account non-mutation & byte-identical `202` non-enumeration, idempotency replay & `409 IDEMPOTENCY_CONFLICT` on changed password/subdomain, `10` unknown privileged fields rejected `400`, reserved & taken subdomain `409`, weak password / missing terms / missing `Idempotency-Key` / invalid email `422`, Unicode NFC + BiDi/control rejections, missing Origin `403`, `PLATFORM`/`SHOPPER` audience rejection `403`, missing CSRF `403`, per-account `429` rate limit, zero raw token/password/email in responses/DB/audit, and `prod` fail-closed email `503` before any DB write.
- **Remote CI:** Commit **`2b13562edcf7e7feaf2b6e328ffee7c596070260`**, run **`52310374832`** — **`5/5` passed** (Hygiene `22s`, Frontend `2m50s`, Backend `18m26s`, OpenAPI `1m30s`, SCA/SBOM/Container `3m29s`).

---

## 10A.2 — Atomic Self-Service Tenant Provisioning (`PHASE_10A2_ATOMIC_TENANT_PROVISIONING_VERIFIED`)

### Implemented Changes

- **Zero duplicate provisioning engine:** Extended `TenantProvisioningService` with `provisionSelfServiceTenant(...)` delegating directly to the existing single-transaction `executeProvisionTenant(...)` path (`tenants` `ACTIVE` with `storefront_published = false`, `reserved_subdomains` `TENANT_ACTIVE`, `tenant_domains` `SUBDOMAIN`/`VERIFIED`/`TlsStatus.PENDING`/`primary_flag=true`, `tenant_settings` `UNREGISTERED`, `onboarding_states`, `StorefrontProvisioningInitializer` `EDITORIAL_DEFAULT`, initial `OWNER` membership with empty `extra_permissions`, dual audit logs, and `onProvisionedInTx` intent completion inside the exact same transaction).
- **Actor-bound idempotency & cross-account isolation:** Stores `provision_key = "ss:" + sha256(idempotencyKey)` (never raw client key) and binds `actor_user_id = ownerMerchantUserId` under `SELF_SERVICE_PROVISION` / `TENANT_PROVISION`. Replay checks `actor_user_id` ownership strictly **before** payload hash comparison so cross-account key reuse fails closed with **`403 FORBIDDEN`** and zero disclosure; same-owner payload mismatch rejects with **`409 IDEMPOTENCY_CONFLICT`**.
- **Ownership verification (`MerchantSignupIdentityService`):** Added `RedisAuthRateLimiter.Action.SIGNUP_PROVISION` and `verifyMerchantForProvisioning(...)` supporting either an active fully authenticated `MERCHANT` session (blocking `MFA_CHALLENGE` and `MFA_ENROLL_REQUIRED`, rejecting mismatched email) or verified `email + password` proof strictly when `mfaEnabled == false` (password-only provisioning blocked with `403 MFA_VERIFICATION_REQUIRED` once MFA is enrolled).
- **HTTP API (`SelfServiceSignupController` / `SelfServiceSignupService` / `SelfServiceSignupDtos` / `TenancySecurityConfigurer`):** Exposed `POST /api/v1/platform/signup/provision` (`permitAll()` guarded by `IdentityAuthFilter` `MERCHANT` audience + CSRF + ownership proof; returns **`201 Created`** on fresh creation and **`200 OK`** on idempotent replay, `Cache-Control: no-store, private`, `Referrer-Policy: no-referrer`, rejecting privileged unknown fields with `400 MALFORMED_REQUEST`). Added `TenancyJdbcRepository` pending intent lookup and completion/supersession methods (`NO` new Flyway migration beyond `V062`).
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `packages/api-client/src/generated/*` (`200`/`201: SelfServiceProvisionResponse`) and exported `SelfServiceProvisionRequest` and `SelfServiceProvisionResponse` from `packages/api-client/src/index.ts`.
- **Checkstyle refactoring:** Decomposed `SelfServiceSignupService.resolveProvisionSpec` into focused helpers (`CyclomaticComplexity <= 12`) and converted `SelfServiceProvisioningIntegrationTests` methods to camelCase `< 150` lines.

### Verification Evidence (`10A.2`)

- **Golden Journeys `A`–`C` & Races `A`–`D` (`SelfServiceProvisioningIntegrationTests`):**
  - `A`: Unverified provisioning rejected `403 EMAIL_VERIFICATION_REQUIRED`; post-verification provisioning creates atomic resource graph with zero fictional products/orders/payments/reservations; real `TenantHostResolver` rejects unpublished storefront `403 TENANCY_NOT_RESOLVED`; replay with omitted optional fields returns `200 idempotentReplay=true`; login enforces `MFA_ENROLL_REQUIRED`; workspace accessible after TOTP confirmation; password-only bypass blocked `403 MFA_VERIFICATION_REQUIRED`; permanent subdomain non-reassignment after archival (`409 CONFLICT`); duplicate initial owner blocked `409 CONFLICT`.
  - `B`: **Race A** (`CountDownLatch` concurrent identical key) -> `[201, 200]`; dynamic `MFA_ENROLL_REQUIRED` downgrade on pre-MFA session immediately after gaining `OWNER` role (`403`); same-key payload mismatch -> `409 IDEMPOTENCY_CONFLICT`; **Race D** cross-account key replay -> `403 FORBIDDEN` zero disclosure; **Race B** concurrent contested subdomain -> `[201, 409]` with loser transaction & idempotency row fully rolled back.
  - `C`: **Race C** forced mid-transaction exception rolls back all tenant/reservation/domain/idempotency rows cleanly with safe retry succeeding on the same key; cross-tenant workspace discovery/settings access denied (`403 MEMBERSHIP_REQUIRED`); `MFA_CHALLENGE` session rejected (`403 MFA_VERIFICATION_REQUIRED`); unknown `storefrontPublished` field rejected (`400 MALFORMED_REQUEST`).
- **Backend & workspace verification:** Full `mvnw clean verify` ran all **`136` Surefire suites (`739/739` tests, `0` fail/err/skip)** cleanly prior to the Checkstyle-only refactor (stopped during repackage by server restart); post-refactor `spotless:apply checkstyle:check package` re-verified `SelfServiceProvisioningIntegrationTests` (`3/3`) + `SelfServiceSignupIntegrationTests` (`17/17`), `Spotless` clean (`916` Java + `8` format files), `Checkstyle` **`0` violations**, `CycloneDX` `191` components, JAR `105,089,085` bytes (remote CI runs all `136` suites on push). Workspace gates passed: `format:check`, `typecheck` `6/6`, `lint` `0/0`, Vitest **`427/427` across `96` files**, `build` `6/6`, `audit --audit-level=high` (`1 low | 1 moderate`), `git diff --check`.
- **Persistent DB preservation:** Compose `commerceos-postgres` verified untouched at **`061|61|0`** with **`80` `FORCE RLS` tables**.
