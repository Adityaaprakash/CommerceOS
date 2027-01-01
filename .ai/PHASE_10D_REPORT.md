# CommerceOS — Phase 10D Report (SaaS Billing & Platform Webhook Engine)

Last updated: `2027-01-01` | Scope: **Phase `10D.1`–`10D.3` Complete & CI-Verified; `10D.4` Locally Verified** (`10D.5`–`10D.6` and `10E` not started).

Starting baseline: Phase `10C` closure commit **`56de6646cee96e030b6e679b5623b14cd8645f1f`** (remote CI **`53098724246`**, **`5/5` passed**: Hygiene `19s`, OpenAPI `1m36s`, Frontend `2m26s`, Backend `18m39s`, SCA/SBOM/Container `4m46s`; `150` Surefire suites / `773` tests; `453/453` Vitest across `103` files; persistent Compose PostgreSQL **`V066`**, `66/66` applied, `0` failed, **`81` `FORCE RLS` tables**).

> Persistent Compose PostgreSQL remains untouched at **`V066`** (`066|66|0`, `81` `FORCE RLS` tables) throughout `10D.1`–`10D.5`. The controlled persistent upgrade is executed strictly during `10D.6`.

## Checkpoint Matrix

| Checkpoint | Scope                                                                             | Commit                | Remote CI             | Status / Marker                                           |
| ---------- | --------------------------------------------------------------------------------- | --------------------- | --------------------- | --------------------------------------------------------- |
| **10D.1**  | Subscription lifecycle, authoritative pricing (`V067`), immutable terms history   | `f0edc39` + `b0ba1f1` | `53106944653` (`5/5`) | `PHASE_10D1_SUBSCRIPTION_BILLING_FOUNDATION_VERIFIED`     |
| **10D.2**  | Isolated platform Razorpay subscription adapter & merchant initiation (`V068`)    | `1b83c15`             | `53112184330` (`5/5`) | `PHASE_10D2_PLATFORM_RAZORPAY_SUBSCRIPTION_INITIATION_OK` |
| **10D.3**  | Separate `platform_webhook_events` inbox (`V069`), HMAC & reconciliation          | `c75891f`             | `53116418163` (`5/5`) | `PHASE_10D3_PLATFORM_BILLING_WEBHOOK_RECONCILIATION_OK`   |
| **10D.4**  | SaaS GST invoices (`V070`), renewal recovery, grace periods & mandate/pre-debit   | Pending               | Pending               | `PHASE_10D4_SAAS_INVOICES_AND_RECOVERY_OK`                |
| **10D.5**  | Merchant subscription & billing management workspace                              | Deferred              | Deferred              | Pending                                                   |
| **10D.6**  | Integrated regression, persistent DB upgrade & Phase 10D closure                  | Deferred              | Deferred              | Pending                                                   |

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

### Remote CI Stamp (`10D.1`)

- Commits: `f0edc39961881738c39e0b992d9a811ba6d42557` + `b0ba1f193d5d0467981d31a2e8f0d52cdf99c27c`
- GitHub Actions run: **`53106944653`** — **`5/5` success** (Hygiene `16s`, OpenAPI `1m28s`, Frontend `2m57s`, Backend `15m37s`, SCA/SBOM/Container `3m22s` on `--failed` rerun after transient Maven Central `HTTP 429`).

---

## 10D.2 — Isolated Platform Razorpay Subscription Adapter & Merchant Initiation (`PHASE_10D2_PLATFORM_RAZORPAY_SUBSCRIPTION_INITIATION_OK`)

### Implemented Changes

- **Migration (`V068__subscription_billing_operations.sql`, pure LF; `V001`–`V067` untouched; persistent Compose DB stays `V066`):**
  - Added tenant-scoped `public.subscription_billing_operations` (`FORCE RLS`, `83` total `FORCE RLS` tables, `SELECT, INSERT, UPDATE` only for `app_runtime`, zero `DELETE`/`TRUNCATE`).
  - Partial unique index `uk_sub_billing_ops_single_active` prevents concurrent active/ambiguous operations per tenant; `uk_sub_billing_ops_ext_sub_id` guarantees global `(provider, external_subscription_id)` uniqueness.
- **Isolated platform billing configuration & adapter (`com.commerceos.platformops.internal.billing`):**
  - `PlatformBillingProperties` (`commerceos.billing`, completely isolated from `commerceos.payments`, `enabled: false` safe default in `application.yml`, zero fake live plan IDs).
  - `PlatformBillingStartupValidator` (fail-closed `prod` validation enforcing `rzp_live_`/`rzp_test_` prefixes, `allowCustomBaseUrl=false`, `https://api.razorpay.com`, `webhookSecret >= 24` chars, and 32-byte AES-256 base64 `masterEncryptionKey`).
  - `PlatformSubscriptionProviderPort` & `RazorpayPlatformBillingAdapter` (official `/v1/subscriptions` create/fetch/cancel contract, `Redirect.NEVER`, bounded connect/read timeouts, zero blind retries on mutations, strict response/plan validation, `SafeMetadataSanitizer.sanitizeSummary`).
  - `SubscriptionBillingOperationJdbcRepository` (fenced lease transitions, `INITIATING` -> `AWAITING_AUTHORIZATION`/`REJECTED`/`OUTCOME_UNKNOWN`, `markConfirmedInTx`, reconciliation lookup).
- **Merchant initiation API (`POST /api/v1/merchant/subscription/change-plan`):**
  - `MerchantSubscriptionInitiationService` enforces `OWNER` (`BILLING_MANAGE`) + fresh MFA step-up + `Idempotency-Key` + `ACTIVE`/`RESTRICTED` tenant status.
  - Executes short lease DB TX -> **out-of-TX** provider API call -> short finalize DB TX. Leaves subscription state unchanged (`TRIALING`/`PENDING_AUTHORIZATION`) until verified webhook/reconciliation confirmation (`10D.3`). Blocks duplicate retries when prior initiation is `OUTCOME_UNKNOWN`.
  - Unknown request fields (`unitPricePaise`, `providerPlanId`) rejected via `fail-on-unknown-properties: true` (`HTTP 400`).
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*`, exported `InitiateSubscriptionChangeRequest` and `SubscriptionOperationResponse`.

### Acceptance Evidence (`10D2-01`–`10D2-20`)

| Verification | Details | Result |
| --- | --- | --- |
| Focused backend suites (`8` suites) | `PlatformBillingAdapterUnitTests` (`2/2`), `PlatformSubscriptionInitiationIntegrationTests` (`2/2`), `SubscriptionBillingFoundationIntegrationTests` (`3/3`, pinned `.target("067")`), `ModuleArchitectureTests` (`2/2`), `PostgresRolesAndFlywayIntegrationTest` (`9/9`, `68` migrations), `PopulatedV042ToV043UpgradeIntegrationTest` (`1/1`, `68` migrations, `83` `FORCE RLS`), `AuditAndOutboxIntegrationTest` (`4/4`), `PostgresRlsAndContextIsolationIntegrationTest` (`84/84`) — **`107/107` passed** | `PASS` |
| Static & contract checks | Spotless clean (`982` Java + `8` format files), Checkstyle **`0` violations**, `OpenApiContractSyncTest` **`1/1`** | `PASS` |
| Preserved boundaries | Persistent Compose DB untouched at **`V066`** (`066\|66\|0`, `81` `FORCE RLS`), `FailClosedEntitlementChecker` active, commerce tables untouched, zero real Razorpay calls | Boundary preserved |

### Remote CI Stamp (`10D.2`)

- Commit: `1b83c15b2c3d2ceccb289cabbfbda6ba22808c3e`
- GitHub Actions run: **`53112184330`** — **`5/5` success** (Hygiene `19s`, OpenAPI `1m39s`, Frontend `2m33s`, Backend `16m6s`, SCA/SBOM/Container `4m11s`).

---

## 10D.3 — Separate Platform Webhook Inbox, HMAC Verification & Reconciliation (`PHASE_10D3_PLATFORM_BILLING_WEBHOOK_RECONCILIATION_OK`)

### Implemented Changes

- **Migration (`V069__platform_webhook_events.sql`, pure LF; `V001`–`V068` untouched; persistent Compose DB stays `V066`):**
  - Added global table `public.platform_webhook_events` (non-tenant `FORCE RLS` matching `platform_outbox_events` / `platform_audit_logs`; total tenant `FORCE RLS` tables unchanged at **`83`**).
  - Least-privilege grants: `SELECT, INSERT, UPDATE` only for `app_runtime` (zero `DELETE`/`TRUNCATE`).
  - Unique dedup index `uk_platform_webhook_events_dedup (provider, environment, provider_event_id)` plus partial indexes for pending and stale-lease worker claiming.
  - Added narrow `SECURITY DEFINER` pre-tenant routing lookup `public.resolve_subscription_by_external_id(text, text)` owned by `rls_lookup_owner` (`SET search_path = pg_catalog, public`, `EXECUTE` granted strictly to `app_runtime`, zero `PUBLIC`).
- **Raw-body HMAC verification & payload encryption (`com.commerceos.platformops.internal.billing`):**
  - `PlatformBillingWebhookVerifier` — constant-time `HmacSHA256` (`MessageDigest.isEqual`) over raw bytes using strictly `commerceos.billing.razorpay.webhook-secret` (+ optional `previousWebhookSecret` rotation grace). Zero references to merchant commerce webhook secrets.
  - `PlatformBillingPayloadCodec` — AES-256-GCM envelope encryption via `EnvelopeAesGcmCodec` bound to `provider|environment|eventRowId` AAD (with explicit `plaintext-minimized` marker only when key is unset in non-`prod`; `prod` startup fails closed without a key).
- **Webhook ingestion API (`POST /api/v1/webhooks/subscription-billing`):**
  - `PlatformBillingWebhookController` rejects client `X-Tenant-Id` headers (`403 TENANCY_NOT_RESOLVED`), enforces `maxPayloadBytes` (`413`), and reads raw bytes prior to JSON parsing. Permitted explicitly in `MerchantSubscriptionSecurityConfigurer`.
  - `PlatformBillingWebhookService` enforces `enabled` fail-closed (`503 PROVIDER_UNAVAILABLE`), validates `X-Razorpay-Event-Id` & HMAC signature, ignores untrusted payload `notes.tenantId`, deduplicates identically (`duplicate=true`), records conflicting payload anomalies (`conflict_detected=true`, `conflict_count + 1`, `PLATFORM_BILLING_WEBHOOK_CONFLICT` audit log), and emits low-cardinality Micrometer counters.
- **Event translation, worker processing & reconciliation:**
  - `PlatformBillingEventTranslator` enforces terminal non-resurrection (`CANCELLED`/`EXPIRED`), stale `pending`/`halted`/`paused` protection against newer `ACTIVE` states, duplicate renewal idempotency, uncharged `authenticated` rejection, and `provider_plan_id` mismatch escalation to `RECONCILIATION_REQUIRED`.
  - `PlatformBillingWebhookProcessor` claims due rows (`FOR UPDATE SKIP LOCKED`), routes strictly via `resolve_subscription_by_external_id`, switches plan snapshot atomically on confirmed activation (`SubscriptionJdbcRepository.applyConfirmedActivationWithPlanInTx`), maps V067 `subscription_terms_history.event_kind` (`ACTIVATED`/`RENEWED`/`PAST_DUE`/`PAUSED`/`RESUMED`/`CANCELLED`/`EXPIRED`), fences completions by `lease_owner`/`lease_generation`, and retries with bounded exponential backoff up to `FAILED`.
  - `PlatformBillingReconciliationService` & `WorkerPlatformBillingScheduler` (`@Profile("worker")`, heartbeat `"billing_reconciliation"`) reconcile missed webhooks and `AWAITING_AUTHORIZATION`/`OUTCOME_UNKNOWN` operations with provider fetches strictly outside DB transactions; ambiguous operations lacking an `externalSubscriptionId` escalate to `RECONCILIATION_REQUIRED` with zero blind `POST /v1/subscriptions` retries.
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*` (`PlatformWebhookAckResponse`, `ReceivePlatformWebhook*`).

### Acceptance Evidence (`10D3`)

| Verification | Details | Result |
| --- | --- | --- |
| Focused backend suites (`8` suites) | `PlatformBillingWebhookAndReconciliationUnitTests` (`3/3`), `PlatformBillingWebhookIntegrationTests` (`2/2` — HMAC, rotation grace, cross-direction wrong-secret rejection, `403` `X-Tenant-Id`, `413` oversized, concurrent dedup, conflict anomaly, forged notes ignored, AES-256-GCM envelope storage, unmatched & plan-mismatch `RECONCILIATION_REQUIRED`, out-of-order & terminal non-resurrection, lease fencing, out-of-TX reconciliation, ambiguous escalation without blind `POST`, `10E` gate), `PlatformSubscriptionInitiationIntegrationTests` (`2/2`), `PlatformBillingAdapterUnitTests` (`2/2`), `SubscriptionBillingFoundationIntegrationTests` (`3/3`), `ModuleArchitectureTests` (`2/2`), `PostgresRolesAndFlywayIntegrationTest` (`9/9`, `69` migrations, V069 grants/ACL), `PopulatedV042ToV043UpgradeIntegrationTest` (`1/1`, `69` migrations, `83` `FORCE RLS`) — **`24/24` passed** | `PASS` |
| Static & contract checks | Spotless clean (`993` Java + `8` format files), Checkstyle **`0` violations**, `OpenApiContractSyncTest` **`1/1`** | `PASS` |
| V067 CHECK constraint catch | Integration test caught `event_kind` receiving `decision.reason()` instead of V067 CHECK values; fixed via `mapHistoryEventKind(...)` and re-verified green | `PASS` |
| Preserved boundaries | Persistent Compose DB untouched at **`V066`** (`066\|66\|0`, `81` `FORCE RLS`), `FailClosedEntitlementChecker` active, commerce tables untouched, zero real Razorpay calls | Boundary preserved |

### Remote CI Stamp (`10D.3`)

- Commit: `c75891f6f9338137be51579a71108fe87bd26f16`
- GitHub Actions run: **`53116418163`** — **`5/5` success** (Hygiene `22s`, OpenAPI `1m45s`, Frontend `2m50s`, Backend `19m10s`, SCA/SBOM/Container `3m28s`).

---

## 10D.4 — B2B SaaS GST Invoices, Renewal Recovery, Grace Periods & Mandate/Pre-Debit (`PHASE_10D4_SAAS_INVOICES_AND_RECOVERY_OK`)

### Reuse Matrix

| Capability | Existing Implementation | 10D.4 Reuse / Extension |
| --- | --- | --- |
| Private storage | `StoragePort`, `StorageBucketPurpose.INVOICES` | Private presigned PDF download (`saas-billing/{tenantId}/{invoiceId}.pdf`, `5m` TTL) |
| PDF rendering | Apache PDFBox 3.x + `LiberationSans-Regular.ttf` | Dedicated `SaasBillingInvoicePdfRenderer` (zero `platformops -> orders` coupling) |
| Outbox notifications | `OutboxPublisher` (`TransactionalOutboxPublisher`) | `billing.{invoice_issued,mandate_authorized,renewal_failed,grace_expired,pre_debit_due,subscription_cancelled}` (`REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`) |
| Merchant tax details | `TenantDirectory.findTaxSettings` & `findPublicTenantProfile` | Authoritative GSTIN / state code / legal name snapshots |
| Subscription & ops | `SubscriptionJdbcRepository`, `PlatformBillingEventTranslator`, `PlatformBillingReconciliationService` | Extended with mandate, pre-debit, grace/retry, and `PAST_DUE`/`PAUSED` recovery |

### Implemented Changes

- **Migration (`V070__saas_billing_invoices_mandates_and_recovery.sql`, pure LF; persistent DB remains `V066`):**
  - Extended `public.subscriptions` with `mandate_status`, `mandate_*_at`, `mandate_last_error`, `mandate_max_amount_paise`, `next_charge_at`, `pre_debit_status`, `pre_debit_*`, `renewal_failure_count`, `last_renewal_failure_at`, `next_retry_at`, and `grace_started_at`.
  - Added global `public.platform_invoice_sequences` (`SELECT, INSERT, UPDATE` only) and tenant-scoped immutable `public.billing_invoices` (`FORCE RLS` = **`84`** tenant `FORCE RLS` tables, `SELECT, INSERT` + column-level `UPDATE (object_key)` only, `trg_billing_invoices_immutable` rejecting financial updates/deletes and `object_key` overwrites).
- **GST & PDF generation (`SaasBillingTaxCalculator`, `SaasBillingInvoicePdfRenderer`, `BillingInvoiceJdbcRepository`, `SaasBillingInvoiceService`):**
  - Exact integer paise GST calculation (`UNCONFIGURED_PROVISIONAL` when seller GSTIN/state/rate unconfigured; `INTRA_STATE` CGST+SGST; `INTER_STATE` IGST; `FYyy-yy` fiscal rollover in `Asia/Kolkata`). Zero fabricated GSTINs, SAC codes, or statutory approvals (`R-05` pending).
  - Idempotent issuance on confirmed paid events (`external_invoice_id` + cycle uniqueness); out-of-TX PDF upload; `OWNER` endpoints `GET /api/v1/merchant/subscription/invoices` and `GET /api/v1/merchant/subscription/invoices/{invoiceId}/download` (cross-tenant IDOR returns `404`).
- **Mandate, pre-debit, grace & recovery (`PlatformBillingEventTranslator`, `PlatformBillingWebhookProcessor`, `PlatformBillingReconciliationService`, `WorkerPlatformBillingScheduler`, `MerchantSubscriptionController`):**
  - `subscription.authenticated` updates `mandate_status = AUTHORIZED` without activating subscription prematurely.
  - `subscription.pending`/`halted` transition to `PAST_DUE` preserving original `grace_end` (`COALESCE`, non-extending on duplicate failure events), computing `graceAnchor = max(current.periodEnd(), dbNow) + graceDays` (respecting `chk_subscriptions_grace_state`), and scheduling bounded exponential retries (`24h..72h`).
  - Pre-debit queueing (`QUEUED`, never falsely `NOTIFIED_PROVIDER`!) within `24h` lead window with `requiresAfa = unitPricePaise > 1_500_000L` (₹15,000 RBI threshold).
  - Added `POST /api/v1/merchant/subscription/recover` (`OWNER` + fresh MFA step-up) and `reconcileRecoverableSubscription(...)` so `PAST_DUE`/`PAUSED` subscriptions recover cleanly out-of-TX even when the initial initiation operation is already `CONFIRMED`.
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*`, exported `BillingInvoiceView`, `BillingInvoiceDownloadResponse`, `SubscriptionOperationSummaryView`, and `SubscriptionRecoveryResponse`.

### Acceptance Evidence (`10D4`)

| Verification | Details | Result |
| --- | --- | --- |
| Focused backend suites (`10` suites) | `PlatformBillingWebhookAndReconciliationUnitTests` (`4/4`), `SaasBillingInvoiceAndRecoveryIntegrationTests` (`2/2`), `PlatformBillingWebhookIntegrationTests` (`2/2`), `PlatformSubscriptionInitiationIntegrationTests` (`2/2`), `SubscriptionBillingFoundationIntegrationTests` (`3/3`), `ModuleArchitectureTests` (`2/2`), `PostgresRolesAndFlywayIntegrationTest` (`9/9`, `70` migrations), `PopulatedV042ToV043UpgradeIntegrationTest` (`1/1`, `70` migrations, `84` `FORCE RLS`), `AuditAndOutboxIntegrationTest` (`4/4`), `PostgresRlsAndContextIsolationIntegrationTest` (`85/85`, all `84` tenant tables) — **`114/114` passed** | `PASS` |
| Static & contract checks | Spotless clean (`998` Java + `8` format files), Checkstyle **`0` violations**, `OpenApiContractSyncTest` **`1/1`** | `PASS` |
| Real bugs caught & fixed | (1) `@ConstructorBinding` required on `PlatformBillingProperties` canonical constructor; (2) `reconcileRecoverableSubscription` added so `PAST_DUE` subscriptions reconcile after initial op is `CONFIRMED`; (3) `grace_end` anchored to `max(periodEnd, dbNow) + graceDays` to satisfy `chk_subscriptions_grace_state` on early renewal failures | `PASS` |
| Preserved boundaries | Persistent Compose DB untouched at **`V066`** (`066\|66\|0`, `81` `FORCE RLS`), `FailClosedEntitlementChecker` active, commerce `invoices`/`orders` untouched, `R-05` & `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING` preserved | Boundary preserved |

### Remote CI Stamp (`10D.4`)

- Commit: `0bcd3e19664db098f926948ccf7717943c369cea`
- GitHub Actions run: **`53125513797`** — **`5/5` success** (Hygiene `19s`, OpenAPI `1m45s`, Frontend `3m43s`, Backend `13m46s`, SCA/SBOM/Container `3m8s`).

---

## 10D.5 — Merchant Subscription & Billing Management Workspace (`LIVE_10D5_MERCHANT_BILLING_WORKSPACE_OK`)

### Implemented Changes

- **Routing, Navigation, RBAC & Cache Isolation:**
  - Added `/billing` route (alias `/merchant/subscription` → `/billing`, nav group `administration`, phase `10D`, icon `Receipt`) in `apps/merchant-dashboard/src/app/routing/routes.ts`, `src/components/navigation/nav-config.ts`, and `src/app/routing/AppRouter.tsx` (lazy-loaded `BillingPage`, excluded from placeholder route generator).
  - Configured `billing: { anyOf: ["BILLING_MANAGE"], ownerOnly: true }` in `apps/merchant-dashboard/src/features/permissions/permissions.ts`.
  - Added tenant-scoped query keys `subscription()` and `billingInvoices()` in `apps/merchant-dashboard/src/lib/query/query-keys.ts` and keyed `BillingWorkspaceView` by `tenantId` with `captureRequestScope`/`isScopeCurrent`/`beginPendingMutation`.
- **Feature Module (`apps/merchant-dashboard/src/features/billing/`):**
  - `api/billing-api.ts`: Generated-DTO typed client over `GET /merchant/subscription`, `GET /merchant/subscription/plans`, `POST /merchant/subscription/change-plan` (`Idempotency-Key`), `GET /merchant/subscription/invoices`, `GET /merchant/subscription/invoices/{invoiceId}/download`, and `POST /merchant/subscription/recover`.
  - `billing-format.ts`: Exact integer paise INR formatting (no float drift), IST timestamps, grace deadline countdown, `V068` operation state mapping (`INITIATING`, `AWAITING_AUTHORIZATION`, `CONFIRMED`, `REJECTED`, `OUTCOME_UNKNOWN`, `RECONCILIATION_REQUIRED`), acronym-aware feature labels, safe URL validation (`https:` only for authorization URLs; loopback HTTP restricted to local non-prod dev downloads via `getSafeExportDownloadHref`).
  - `hooks/useBillingStepUp.ts`: Reusable fresh MFA step-up wrapper for `BILLING_MANAGE`.
  - `components/SubscriptionOverviewCard.tsx`: Authoritative plan/cycle/mandate/pre-debit view with RBI > ₹15,000 AFA alert, `BLOCKED_BY_PENDING_PHASE_10E` gate banner, and provisional `R-02`/`R-05` notices (fixed Axe `definition-list` semantics by placing subtext inside `<dd>`).
  - `components/PaymentRecoveryBanner.tsx`: Shown on `PAST_DUE`, `PAUSED`, `PENDING_AUTHORIZATION`, or active/ambiguous operations with grace countdown, failure count, honest non-duplication copy, safe HTTPS `Complete authorization` link, and MFA-gated `Check provider status` button.
  - `components/PlanSelectionSection.tsx`: Server-authoritative plan cards with `CheckCircle2` / `MinusCircle` entitlement indicators, current-plan lock, blocking-operation lock preventing blind duplicate `POST`s, and confirmation `Dialog` reusing one stable `Idempotency-Key` per attempt.
  - `components/BillingInvoicesSection.tsx` & `components/TermsHistorySection.tsx`: Keyboard-focusable horizontally scrollable tables (`role="region"`, `aria-label`, `tabIndex={0}`), `Provisional (R-05)` badge, CGST/SGST/IGST breakdown, and safe private presigned PDF download trigger (`triggerSecureAttachmentDownload`) with zero browser storage persistence.
  - `pages/BillingPage.tsx`: Composed workspace with loading skeletons, error/retry states, empty states, live feedback alerts, and workspace-switch isolation.
- **Tests & Live E2E:**
  - `apps/merchant-dashboard/src/__tests__/merchant-billing-10d5.test.tsx` (`7/7` passing).
  - `apps/merchant-dashboard/e2e/verify-10d5.mjs` (`LIVE_10D5_MERCHANT_BILLING_WORKSPACE_OK`).

### Acceptance Evidence (`10D5`)

| Verification | Details | Result |
| --- | --- | --- |
| Workspace gates | Prettier `format:check`, `peers check`, `typecheck` (`6/6`), `eslint .`, `merchant-dashboard` build (`BillingPage` chunk `30.88 kB` / `9.32 kB` gzip), `git diff --check` | `PASS` |
| Merchant dashboard Vitest | **`199/199`** across **`45`** test files (incl. `merchant-billing-10d5.test.tsx` **`7/7`**) | `PASS` |
| Live Playwright + backend (`verify-10d5.mjs`) | Packaged JAR + disposable PG upgraded to **`070\|70\|0`**; checks `kitroom_past_due_ambiguous_invoice_rendered`, `responsive_9_viewports_zero_overflow` (`320, 360, 375, 390, 768, 1024, 1280, 1440, 1920`, all `0px` overflow), `workspace_switch_clears_billing_state_and_dialog_opens`, `manager_denied_billing_route`; zero `localStorage`/`sessionStorage` writes | `PASS` |
| Accessibility (5-tag `axe-core`) | Desktop `1440x900`: **`0` violations** (`0` serious); Mobile `390x844`: **`0` violations** (`0` serious) — caught & fixed `definition-list` and `scrollable-region-focusable` live | `PASS` |
| Visual evidence | `docs/evidence/phase-10d/10d5-billing-desktop-1440.png`, `10d5-billing-mobile-390.png`, `10d5-billing-confirm-dialog.png`, `verify-10d5-results.json` (visually inspected & polished) | `PASS` |
| Preserved boundaries | Persistent Compose DB untouched at **`V066`** (`066\|66\|0`, `81` `FORCE RLS`), `FailClosedEntitlementChecker` active, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `R-02`/`R-05` provisional | Boundary preserved |

### Remote CI Stamp (`10D.5`)

- Commit: `73b9776680a809b017bdfb210b8796aead629866`
- GitHub Actions run: **`53129762270`** — **`5/5` success** (Hygiene `23s`, OpenAPI `1m47s`, Frontend `2m36s`, Backend `21m4s`, SCA/SBOM/Container `3m33s`).

---

## 10D.6 — Integrated Regression, Persistent `V066 → V070` Upgrade & Formal Phase `10D` Closure

**Status:** `PHASE 10D COMPLETE — ENGINEERING VERIFIED` (pending `10D.6` commit CI confirmation; **STOP strictly before Phase `10E`**)

### Consolidated Regression Totals

| Gate | Result |
| --- | --- |
| Backend `mvnw clean verify` (`task-16240`, `1h 51m`) | **`794/794` tests passed across `157` Surefire suites (`0` failures, `0` errors, `0` skipped)** |
| Spotless & Checkstyle | Spotless clean (**`998`** Java + **`8`** format files); Checkstyle **`0` violations** |
| CycloneDX 1.5 SBOM & packaged JAR | **`191` components** (`bom.json`); `commerceos-backend-0.1.0-SNAPSHOT.jar` (**`105,566,951` bytes**) |
| OpenAPI & TypeScript SDK | `pnpm openapi:check` **`PASS`** (`OpenApiContractSyncTest` `1/1`, zero drift) |
| Workspace Vitest (`task-16226` + `task-16230`) | **`460/460` across `104` files** (`api-client` `8/8`, `ui` `5/5`, `validation` `7/7`, `merchant-dashboard` `199/199` [`45` files — note `auth-9a3.test.tsx:107` timed out once under parallel jsdom load and passed `9/9` solo], `platform-admin` `1/1`, `storefront` `240/240` [`55` files]) |
| Formatting, peers, types, lint, builds, audit | Prettier `format:check`, `peers check`, `typecheck` **`6/6`**, `eslint .` (`0` warnings/errors), `pnpm build` **`6/6`**, `pnpm audit --audit-level=high` **`0` high/critical** (`3 low \| 5 moderate`), `git diff --check` |

### Controlled Persistent Compose PostgreSQL Upgrade (`V066 → V070`)

- **Pre-upgrade snapshot:** `FLYWAY=066|66|0`, `V001_V066_MD5=2a2f9de01505275d572c461a9285180a`, `FORCE_RLS=81`, `COUNTS=tenants:2|domains:2|reserved:31|products:12|orders:0|invoices:0|plans:3|subscriptions:0|audit_logs:83`, `APP_RUNTIME=false|false|false|false|true`.
- **Backup (external):** `C:\Projects\commerceos-backups\commerceos-pre-10d6-v066-20270101T133348Z.dump` (**`762,194` bytes**, SHA-256 **`5a67a05d29befb05dddea8a262e719c5f2f6c8f6f3509e50bea88f6e432a4dcb`**, `pg_restore --list`: `1304` lines) + `.sha256` sidecar. All prior backups preserved.
- **Isolated restore check (`DISPOSABLE_RESTORE_10D6_OK`):** Fresh `postgres:16.15-alpine` container restored with `--single-transaction --exit-on-error` → `PG_RESTORE_EXIT=0`, exact matching `066|66|0`, checksum MD5, `FORCE_RLS=81`, counts, and `APP_RUNTIME` flags.
- **`MigrationRunnerMain` Pass 1 (`migration_owner`):** `MIGRATION_OK version=070 applied=4 flyway_elapsed_ms=2284 elapsed_ms=3165` (`V067` `-518214636`, `V068` `-1346855500`, `V069` `-1933016842`, `V070` `385033420`).
- **`MigrationRunnerMain` Pass 2 (idempotent):** `MIGRATION_OK version=070 applied=0 flyway_elapsed_ms=1065 elapsed_ms=1584`.
- **Post-upgrade invariants (`PERSISTENT_V066_TO_V070_UPGRADE_OK`):** `070|70|0`, `V001_V066_MD5` unchanged (**`2a2f9de01505275d572c461a9285180a`**), **`FORCE_RLS=84`**, all counts unchanged, `billing_invoices` `UPDATE` column privilege = **`object_key`** only, `BILLING_DANGEROUS_GRANTS=0`, `ANY_TRUNCATE_GRANTS=0`, `trg_billing_invoices_immutable` active (`1`), `resolve_subscription_by_external_id` owned by `rls_lookup_owner` (`secdef=true`, `app_exec=true`, `pub_exec=false`), `APP_RUNTIME=false|false|false|false|true`.
- **Dual packaged JAR boot (`DUAL_JAR_BOOT_V070_OK`, `billing.enabled=false`, demo seeders off, 2 cycles):** API `/actuator/health` HTTP `200` `UP` (`18088`), Worker `/healthz` HTTP `200` `UP` (`8082`, `dbUp=true`, `loopHealthy=true`), post-boot persistent DB unchanged (`070|70|0` & exact counts).

### Golden Journeys (`A–T`), Runbook & Security/Financial Review

- **Evidence JSON:** [`docs/evidence/phase-10d/verify-10d6-closure.json`](../docs/evidence/phase-10d/verify-10d6-closure.json) (`A–T` **20/20 `PASS`**).
- **Operations runbook:** [`docs/operations/saas-billing-runbook.md`](../docs/operations/saas-billing-runbook.md).
- **Security & financial review:** Strict isolation from merchant commerce payments/orders/invoices verified (`ModuleArchitectureTests` `2/2`); zero browser-only activations; exact integer paise math; non-extending grace periods (`COALESCE`); column-level `object_key` immutability trigger; zero `localStorage`/`sessionStorage` persistence; HMAC-SHA256 webhook verification with `X-Tenant-Id` `403` and `SECURITY DEFINER` lookup; provisional `R-02`/`R-05` notices intact.
- **Preserved open gates (unwaived):** `BLOCKED_BY_PENDING_PHASE_10E`, `ADR-017` Option B, `R-01`–`R-05`, `R-07`, `EMAIL-01` (`REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`), `ENT-01`, `TLS-01`, `PITR-01`, `KMS-01`, `MON-01`, `CADDY-CVE`, `A11Y-01` (`MANUAL_NVDA_PENDING`), `GH-01` (`MAIN_PROTECTED=False`), `DEP-01` (`3 low | 5 moderate`), `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`.
