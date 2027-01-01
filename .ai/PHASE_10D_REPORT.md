# CommerceOS — Phase 10D Report (SaaS Billing & Platform Webhook Engine)

Last updated: `2027-01-01` | Scope: **Phase `10D.1` Complete** (`10D.2`–`10D.6` and `10E` not started).

Starting baseline: Phase `10C` closure commit **`56de6646cee96e030b6e679b5623b14cd8645f1f`** (remote CI **`53098724246`**, **`5/5` passed**: Hygiene `19s`, OpenAPI `1m36s`, Frontend `2m26s`, Backend `18m39s`, SCA/SBOM/Container `4m46s`; `150` Surefire suites / `773` tests; `453/453` Vitest across `103` files; persistent Compose PostgreSQL **`V066`**, `66/66` applied, `0` failed, **`81` `FORCE RLS` tables**).

> Persistent Compose PostgreSQL remains untouched at **`V066`** (`066|66|0`, `81` `FORCE RLS` tables) throughout `10D.1`–`10D.3`. Migrations `V067+` are verified strictly on disposable Testcontainers PostgreSQL instances until Phase `10D.6`.

## Checkpoint Matrix

| Checkpoint | Scope                                                                             | Commit  | Remote CI | Status / Marker                                     |
| ---------- | --------------------------------------------------------------------------------- | ------- | --------- | --------------------------------------------------- |
| **10D.1**  | Subscription lifecycle, authoritative pricing (`V067`), immutable terms history   | Pending | Pending   | `PHASE_10D1_SUBSCRIPTION_BILLING_FOUNDATION_VERIFIED` |
| **10D.2**  | Isolated platform Razorpay subscription adapter & merchant initiation             | Deferred | Deferred | `PHASE_10D2_PLATFORM_RAZORPAY_SUBSCRIPTION_INITIATION_OK` |
| **10D.3**  | Separate `platform_webhook_events` inbox, HMAC verification & reconciliation      | Deferred | Deferred | `PHASE_10D3_PLATFORM_BILLING_WEBHOOK_RECONCILIATION_OK` |

## Capability Reuse Matrix (`10D.1`–`10D.3`)

| Capability                   | Existing Implementation                                                       | Phase 10D Reuse / Extension                                                            | Financial Isolation Boundary |
| ---------------------------- | ----------------------------------------------------------------------------- | -------------------------------------------------------------------------------------- | ---------------------------- |
| Plans & entitlements         | `V006` `public.plans` / `public.entitlements`, `PlanCatalogRepository`        | `V067` additive interval, trial eligibility, provisional flag, availability window     | Global read-only catalog     |
| Tenant subscriptions         | `V063` `public.subscriptions`, `SubscriptionJdbcRepository`, `TrialProvisioningInitializer` | `V067` additive snapshot, provider linkage, `PENDING_AUTHORIZATION`/`PAUSED`, `subscription_terms_history` | Tenant `FORCE RLS`, no `DELETE`/`TRUNCATE` |
| Onboarding summary           | `MerchantOnboardingDtos.TrialSubscriptionView`, `MerchantOnboardingService`   | Reused directly inside `MerchantSubscriptionResponse`; effective state filter updated  | Read-only summary            |
| Entitlement enforcement      | `FailClosedEntitlementChecker`                                                | Preserved untouched (`BLOCKED_BY_PENDING_PHASE_10E`)                                   | No Phase `10E` bypass        |
| Crypto & HMAC primitives     | `EnvelopeAesGcmCodec`, constant-time `HmacSHA256` (`MessageDigest.isEqual`)   | Reused for platform billing encrypted webhook payload & raw-body verification          | Separate platform secrets    |
| RBAC & tenant isolation      | `MerchantAuthorizationGuard`, `WorkspacePermission.BILLING_MANAGE` (`OWNER`)  | Enforced on `/api/v1/merchant/subscription/**`                                         | Zero commerce payment coupling |
| Provider HTTP & worker model | `RazorpayPaymentProviderAdapter` patterns, `WorkerHeartbeatTracker`           | Dedicated platform Razorpay adapter & scheduler in `10D.2`/`10D.3`                     | Separate credentials & inbox |

## Preserved External & Phase `10E` Gates

- `ADR-017` Option B (actual Assisted Pilot production deployment deferred until after `10G`).
- `ENT-01` (`FailClosedEntitlementChecker` active — `BLOCKED_BY_PENDING_PHASE_10E`).
- `R-01`–`R-05` (incl. `R-02` provisional pricing & `R-05` CA/GST/recurring-payment compliance review), `R-07`, `EMAIL-01`, `TLS-01`, `PITR-01`, `KMS-01`, `MON-01`, `CADDY-CVE`, `A11Y-01` (`MANUAL_NVDA_PENDING`), `GH-01` (`MAIN_PROTECTED=False`), `DEP-01` (`3 low | 5 moderate`).
- Real Razorpay Subscriptions API, live recurring e-mandate / UPI AutoPay, RBI pre-debit notifications, and SaaS GST invoicing remain unverified externally until `Remaining 10P` / `10D.4`.

---

## 10D.1 — Subscription Lifecycle & Authoritative Pricing Foundation (`PHASE_10D1_SUBSCRIPTION_BILLING_FOUNDATION_VERIFIED`)

### Implemented Changes

- **Migration (`V067__subscription_billing_foundation.sql`, pure LF; `V001`–`V066` untouched; persistent Compose DB stays `V066`):**
  - Extended `public.plans` with `billing_interval`, `trial_eligible` (`STARTER` v1 backfilled `true`), `pricing_provisional` (default `true`), `available_for_new_subscriptions`, and `effective_from`/`effective_until` CHECK window.
  - Extended `public.subscriptions` (zero recreation) with `PENDING_AUTHORIZATION`/`PAUSED` states, immutable pricing/plan snapshot fields (`plan_code_snapshot`, `plan_version_snapshot`, `billing_interval`, `currency`, `unit_price_paise`, `tax_rate_bps`, `pricing_provisional`), provider linkage (`provider`, `provider_plan_id`, `provider_environment`, `provider_status`, `uk_subscriptions_provider_external_id`), pending operation pointers, paid-period bounds, cancellation/expiry timestamps, and `last_transition_*`. Backfilled existing rows strictly per tenant under active `FORCE RLS` (`DO $$` loop with `set_config('app.tenant_id', ...)`, zero RLS bypass).
  - Expanded `uk_subscriptions_single_effective_per_tenant` to cover `('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED')`.
  - Added immutable append-only `public.subscription_terms_history` (`FORCE RLS`, `82` total `FORCE RLS` tables, `SELECT, INSERT` only for `app_runtime`, zero `UPDATE`/`DELETE`/`TRUNCATE`).
- **Lifecycle policy & domain contracts (`SubscriptionState`, `BillingInterval`, `SubscriptionLifecyclePolicy`):**
  - Explicit transition graph rejecting browser-only activations, unverified renewals, terminal resurrections (`CANCELLED`/`EXPIRED`), and regressions (`ACTIVE -> TRIALING`).
  - Trial/grace boundary checks, timezone-safe `computeNextPeriodEnd` (`plusMonths`/`plusYears`, zero hardcoded years), and checked minor-unit arithmetic (`Math.multiplyExact`, `Math.addExact`).
- **Catalog, trial compatibility & read API:**
  - Extended `PlanModels.PlanDefinition` (backward-compatible 8-arg constructor), `PlanCatalogRepository`, and `PlanCatalogService.resolveSelectablePlan(code, version, now)`.
  - Extended `SubscriptionJdbcRepository` (optimistic `WHERE version = :expectedVersion`, locking helpers, append-only history), `TrialProvisioningInitializer` (writes `TRIAL_STARTED` snapshot inside provisioning TX), and `MerchantOnboardingService` (reuses `TrialSubscriptionView` across all 5 effective states).
  - Added `GET /api/v1/merchant/subscription` and `GET /api/v1/merchant/subscription/plans` (`OWNER` / `BILLING_MANAGE`, `ETag`, `Cache-Control: no-store`, `BLOCKED_BY_PENDING_PHASE_10E` preserved, zero secrets).
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*`, exported `MerchantSubscriptionResponse`, `PlanCatalogItemView`, `PlanEntitlementView`, and `SubscriptionTermsSnapshotView`.

### Acceptance Evidence (`10D1-01`–`10D1-20`)

| Verification | Details | Result |
| --- | --- | --- |
| Focused backend suites (`7` suites) | `SubscriptionLifecyclePolicyUnitTests` (`3/3`), `SubscriptionBillingFoundationIntegrationTests` (`3/3`), `ModuleArchitectureTests` (`2/2`), `PostgresRolesAndFlywayIntegrationTest` (`9/9`, `67` migrations), `PopulatedV042ToV043UpgradeIntegrationTest` (`1/1`, `67` migrations, `82` `FORCE RLS`), `SelfServiceTrialAndOnboardingIntegrationTests` (`3/3`), `TenancyEndToEndIntegrationTests` (`5/5`) — **`26/26` passed** | `PASS` |
| Static & contract checks | Spotless clean (`974` Java + `8` format files), Checkstyle **`0` violations**, `OpenApiContractSyncTest` **`1/1`** | `PASS` |
| `FORCE RLS` upgrade catch | Initial `V067` plain `UPDATE` matched `0` rows under `FORCE RLS`; fixed to per-tenant `set_config` loop and re-verified (`populatedV066ToV067UpgradeBackfillsSnapshotAndPreservesForceRls` `PASS`) | `PASS` |
| Preserved boundaries | Persistent Compose DB untouched at **`V066`**, `FailClosedEntitlementChecker` active, commerce tables untouched, zero real Razorpay calls | Boundary preserved |
