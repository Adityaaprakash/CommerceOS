# CommerceOS — Phase 10E Engineering Report: Entitlements, Atomic Usage Counters & Restricted Mode

**Status:** IN PROGRESS (`10E.1` implementing) | **Branch:** `main` | **Target baseline DB:** `V070` → `V071` (`84+ FORCE RLS` tables)

---

## 1. Objective & Architecture Alignment

Phase `10E` replaces the intentional pre-10E fail-closed stub (`FailClosedEntitlementChecker` / `BLOCKED_BY_PENDING_PHASE_10E`) with real, fail-closed, PostgreSQL-authoritative plan entitlement resolution, atomic `usage_counters` concurrency enforcement (`SELECT ... FOR UPDATE`), deterministic `PAST_DUE` grace-period expiry into `TenantStatus.RESTRICTED`, restricted-mode commerce boundaries preserving fulfilment/refunds/exports/billing-recovery, and merchant `/billing` quota/restriction UX.

All work preserves the repository's existing unwaived commercial, legal, infrastructure, and manual gates (`R-01`–`R-05`, `R-07`, `ADR-017`, `EMAIL-01`, `TLS-01`, `PITR-01`, `KMS-01`, `MON-01`, `CADDY-CVE`, `A11Y-01`, `GH-01`). Commercial pricing and seeded limits remain provisional (`pricing_provisional = true`) pending owner/commercial lock (`R-02`).

---

## 2. Starting Verified Baseline (`10D.6` Closure)

- **HEAD:** `90504552b8c4d4ea7a53ea84c8ce411740dae39c` (`chore(phase10d): complete saas billing regression and database upgrade`)
- **Remote CI:** `53146757560` — `5/5` jobs passed
- **Persistent PostgreSQL:** `070|70|0` (`84` `FORCE RLS` tables), healthy alongside Redis `7.4.12-alpine` and MinIO
- **Authoritative Seed (`V006` + `V063` + `V067` + `V070`):** `STARTER` v1 (`79900` paise/mo, `trial_eligible = true`), `GROWTH` v1 (`149900` paise/mo, `trial_eligible = false`), `PRO` v1 (`299900` paise/mo, `trial_eligible = false`), all `MONTHLY` & `pricing_provisional = true`.

---

## 3. Section 3.1–3.3 Authoritative Audit

### 3.1 Complete Seeded Entitlement Matrix Audit (`V006__plans_entitlements_seed.sql` — 11 Feature Codes)

All 11 keys seeded in `public.entitlements` map strictly to documented capabilities in `.ai/PRODUCT_REQUIREMENTS.md` §8 and `.ai/BUSINESS_RULES.md` `BR-SAAS-03`:

| # | `feature_code` | `STARTER` (₹799) | `GROWTH` (₹1,499) | `PRO` (₹2,999) | Data Type / Semantics | Authoritative Enforcement Point(s) | Downgrade & `RESTRICTED` Semantics |
|---|---|---|---|---|---|---|---|
| 1 | `max_products` | `limit=100, enabled=t` | `limit=500, enabled=t` | `limit=2500, enabled=t` | Integer count of non-archived products (`status <> 'ARCHIVED'`) | `CatalogEntitlementPolicy.checkProductCreationAllowed` (`ProductService`), unarchive/restore if added (`10E.2` counter) | Existing products retained read-only/publish-locked as appropriate; new product creation exceeding limit returns `409 PLAN_LIMIT_REACHED`; `RESTRICTED` blocks publishing & new creation (`403 TENANT_RESTRICTED`). |
| 2 | `max_skus` | `limit=500, enabled=t` | `limit=2500, enabled=t` | `limit=15000, enabled=t` | Integer count of active variants (`active = true`) | `CatalogEntitlementPolicy.checkSkuCreationAllowed` (`VariantService.createVariant` & variant reactivation in `10E.2`) | Existing active SKUs retained; new/reactivated active SKU exceeding limit returns `409 PLAN_LIMIT_REACHED`. |
| 3 | `max_monthly_orders` | `limit=250, enabled=t` | `limit=1500, enabled=t` | `limit=10000, enabled=t` | Integer monthly placed real commerce orders (`is_test = false`, key period `YYYY-MM`) | `CheckoutOrderService` (`is_test = false` real order placement in `10E.2`); isolated onboarding `TEST` orders (`is_test = true`) excluded; soft alert `>= 80%` surfaced in `/billing` | Existing placed orders never deleted or blocked from fulfilment/refunds; new real checkouts above monthly limit fail cleanly (`409 PLAN_LIMIT_REACHED`). |
| 4 | `max_staff_seats` | `limit=2, enabled=t` | `limit=5, enabled=t` | `limit=15, enabled=t` | Integer occupied seats (`ACTIVE` memberships + pending unexpired invitations) | `StaffAdministrationService` (`createInvitation` / `acceptInvitation` in `10E.2`) | Downgrade retains existing staff logins; new invites/accepts above cap rejected (`409 PLAN_LIMIT_REACHED`); membership removal/invite revoke frees capacity. |
| 5 | `max_storage_mb` | `limit=1024, enabled=t` | `limit=5120, enabled=t` | `limit=25600, enabled=t` | Integer MiB quota (`1 MiB = 1,048,576 bytes`), tracked with byte-accurate counter (`10E.2`) & ceiling MiB check (`10E.1`/`10E.2`) | `CatalogEntitlementPolicy.checkMediaUploadAllowed` (`MediaService.initiateUpload` reserve, `completeUpload` / `REJECTED` / derivative / expiration release in `10E.2`) | Downgrade retains published media while blocking new uploads exceeding quota. |
| 6 | `custom_domain_enabled` | `limit=0, enabled=f` | `limit=1, enabled=t` | `limit=1, enabled=t` | Boolean enablement + non-disconnected custom host limit (`1`) | `MerchantDomainService` (`registerCustomDomain`, `rotateChallenge`, `verifyDomain`, `probeCustomDomainEntitlement`) | `STARTER` (`enabled=f`) rejects custom domain mutations with `403 FORBIDDEN`; permanent `<slug>.<baseDomain>` subdomain always allowed; domain disconnection always permitted across downgrades & `RESTRICTED`. |
| 7 | `analytics_retention_days` | `limit=90, enabled=t` | `limit=365, enabled=t` | `limit=730, enabled=t` | Integer historical query lookback days | `MerchantAnalyticsQueryService` (date window enforcement in `10E.2`) | Historical daily aggregates retained cleanly in PostgreSQL; out-of-window range requests rejected (`409 PLAN_LIMIT_REACHED` / `403`). |
| 8 | `feature_addons_enabled` | `limit=5, enabled=t` | `limit=25, enabled=t` | `limit=100, enabled=t` | Boolean enablement + max active add-on definitions cap | `CatalogEntitlementPolicy.checkAddonCreationAllowed` (`AddonService`) | Downgrade retains existing active add-ons; adding new definitions beyond cap returns `409 PLAN_LIMIT_REACHED`. |
| 9 | `feature_coupons_enabled` | `limit=10, enabled=t` | `limit=50, enabled=t` | `limit=200, enabled=t` | Boolean enablement + max active coupons cap | `CouponService` (`createCoupon` / coupon activation in `10E.2`) | Downgrade retains existing coupons; creating/activating excess active coupons returns `409 PLAN_LIMIT_REACHED`. |
| 10 | `feature_csv_exports` | `limit=NULL, enabled=t` | `limit=NULL, enabled=t` | `limit=NULL, enabled=t` | Boolean flag (`limit_value = NULL` => unbounded when `enabled=t`, rate-limited by existing job limits) | `MerchantExportService` (`createExport` in `10E.2`) | Accounting/compliance/privacy exports are never paywalled permanently and remain permitted during `RESTRICTED` mode (`10E.3`). |
| 11 | `remove_platform_badge` | `limit=NULL, enabled=f` | `limit=NULL, enabled=t` | `limit=NULL, enabled=t` | Boolean storefront branding entitlement (`true` permits omitting footer badge) | `StorefrontReadService` (`showPlatformBadge` / badge flag in `StorefrontConfigResponse`) & `StorefrontFooter.tsx` (`10E.2`/`10E.3`) | `STARTER` always displays badge (`enabled=f`); downgrade restores badge automatically. |

### 3.2 Authoritative Resolution Semantics (`AuthoritativeEntitlementChecker`)

Every entitlement decision follows deterministic fail-closed ordering anchored to PostgreSQL + injected UTC `Clock`:

1. **Context Isolation Guard:** `TenantContextHolder.currentTenantId()` and `TenantContextHolder.activeTransactionTenantId()`, when bound, must equal the requested `tenantId` (`403 TENANCY_NOT_RESOLVED` on conflict). DB reads always execute inside `TenantTransactionExecutor` bound to `tenantId` under PostgreSQL `FORCE RLS`.
2. **Tenant Status Guard:**
   - Missing tenant → `403 TENANCY_NOT_RESOLVED`
   - `SUSPENDED`, `ARCHIVED`, `PROVISIONING` → `403 TENANT_SUSPENDED` / `403 FORBIDDEN`
   - `RESTRICTED` → `403 TENANT_RESTRICTED` on feature/quota entitlement checks (with explicit non-entitlement/compliance paths preserved for existing order fulfilment, refunds, tracking, billing recovery, domain disconnect, and compliance exports in `10E.2`/`10E.3`)
   - `ACTIVE` → proceed to subscription check.
3. **Subscription State & Deadline Guard (`clock.instant()`):**
   - No subscription row → `403 FORBIDDEN` (`SUBSCRIPTION_MISSING`)
   - `TRIALING` → allowed iff `trial_end != null && now.isBefore(trial_end)` (expired trial fails closed `403 FORBIDDEN` immediately even before background sweep)
   - `ACTIVE` → allowed iff `period_end != null && now.isBefore(period_end)` (un-renewed expired period fails closed `403 FORBIDDEN`)
   - `PAST_DUE` → allowed during `7d` grace iff `grace_end != null && now.isBefore(grace_end)` (`BR-SAAS-02`); at/after `grace_end` fails closed `403 FORBIDDEN` (`SUBSCRIPTION_EXPIRED`)
   - `PENDING_AUTHORIZATION`, `PAUSED`, `CANCELLED`, `EXPIRED` → ALWAYS `403 FORBIDDEN` (never grants upgraded/unverified entitlements).
4. **Pinned Plan Version & Feature Lookup (`plan_id`):**
   - Plan resolved strictly by pinned `subscriptions.plan_id` (not mutable code lookup).
   - Missing plan or `plans.status <> 'ACTIVE'` fails closed `403 FORBIDDEN`.
   - Unknown `featureCode` or `enabled = false` fails closed `403 FORBIDDEN`.
   - Quota check (`limitValue != null && requestedUnits > limitValue`) fails with `409 PLAN_LIMIT_REACHED` (`ApiErrorCode.PLAN_LIMIT_REACHED`).
5. **Safe Plan Matrix Caching (`EntitlementCacheService`):**
   - Lightweight tenant+subscription+plan header check ALWAYS runs against PostgreSQL inside the active tenant transaction (`FORCE RLS` active), keeping tenant status, subscription state/version, and billing deadlines 100% authoritative with zero stale-window risk.
   - Parsed 11-row `PlanEntitlementMatrix` objects are cached by `(planId, planStatus, planUpdatedAt, entitlementCount, entitlementMaxUpdatedAt)` (max 256 entries, 5m TTL) with explicit after-commit/Redis invalidation hooks on subscription transitions.

### 3.3 Reconciliation of Pre-10E Placeholders

- `FailClosedEntitlementChecker` is replaced as the active Spring `EntitlementChecker` bean by `@Service AuthoritativeEntitlementChecker` (`@Service` removed from `FailClosedEntitlementChecker` to prevent bean conflicts while keeping `TestCatalogEntitlementConfig`'s `@Primary` functional for legacy isolated catalog tests).
- `MerchantOnboardingService`'s pre-10E dummy `"feature_storefront_publish"` lookup (not in `V006`) is replaced by `EntitlementChecker.requireActiveEntitlementAccess(tenantId)` so ready `TRIALING` / `ACTIVE` / in-grace `PAST_DUE` workspaces unlock live storefront publication (`READY_TO_PUBLISH`), while expired/cancelled/restricted workspaces remain fail-closed `403`.
- Hardcoded `"BLOCKED_BY_PENDING_PHASE_10E"` gate reporting in backend onboarding, subscription, initiation, trial audit, and domain status probing is replaced with live authoritative gate evaluation (`ENFORCED`, `PLAN_UPGRADE_REQUIRED`, `SUBSCRIPTION_EXPIRED`, `SUBSCRIPTION_INACTIVE`, `TENANT_RESTRICTED`, `TENANT_SUSPENDED`).

---

## 4. Checkpoint Progress & Verification Log

### Checkpoint `10E.1` — Entitlement Foundation & Authoritative Plan Resolution (`IMPLEMENTED_VERIFIED`)
- **Deliverables:**
  - `ApiErrorCode.TENANT_RESTRICTED` (`403`) & `ApiErrorCode.PLAN_LIMIT_REACHED` (`409`).
  - Expanded `EntitlementChecker` SPI (`requireFeatureEnabled`, `requireWithinLimit`, `requireActiveEntitlementAccess`, `hasFeatureEnabled`, `resolveEnforcementGateStatus`).
  - `AuthoritativeEntitlementChecker` (`@Service`, PostgreSQL + `FORCE RLS` + `Clock` authoritative across all `11` seeded keys, `TenantContextHolder` consistency, `TRIALING`/`ACTIVE`/`PAST_DUE` deadlines, fail-closed `PENDING_AUTHORIZATION`/`PAUSED`/`CANCELLED`/`EXPIRED`/`RESTRICTED`/`SUSPENDED`/missing/archived plans).
  - `EntitlementCacheService` (`@Service`, bounded `PlanMatrixCacheKey` LRU cache + PostgreSQL version/stamp check + post-commit invalidation via `SubscriptionJdbcRepository` + best-effort Redis epoch invalidation).
  - Replaced `FailClosedEntitlementChecker` `@Service` bean (`FailClosedEntitlementChecker` retained non-Spring for legacy SPI checks), replaced `BLOCKED_BY_PENDING_PHASE_10E` & dummy `"feature_storefront_publish"` in `MerchantOnboardingService`, `MerchantSubscriptionService`, `MerchantSubscriptionInitiationService`, `MerchantDomainDtos`/`MerchantDomainService`, and `TrialProvisioningInitializer`.
  - Added `EntitlementResolutionIntegrationTests` (`3/3` tests covering `STARTER`/`GROWTH`/`PRO` across all `11` keys, expiry boundaries, plan version pinning/archival, downgrade clamping, restricted/suspended states, forged `X-Tenant-Id`/context conflicts, and stamp-verified cache hits/invalidation) and updated pre-10E placeholder test assertions.
- **Verification Results:**
  - Backend Spotless (`1001` Java + `8` formatting files) & Checkstyle (`0` violations): **PASS**
  - Focused backend regression (`13` suites: `EntitlementResolutionIntegrationTests`, `ModuleArchitectureTests`, `ExecutionProfileAndSpiTests`, `CatalogFailClosedEntitlementIntegrationTest`, `SelfServiceTrialAndOnboardingIntegrationTests`, `StorefrontPublicationGateIntegrationTests`, `MerchantCustomDomainLifecycleIntegrationTests`, `MerchantDomainRoutingAndDisconnectIntegrationTests`, `SubscriptionBillingFoundationIntegrationTests`, `PlatformSubscriptionInitiationIntegrationTests`, `PlatformBillingWebhookIntegrationTests`, `SaasBillingInvoiceAndRecoveryIntegrationTests`, `TenancyEndToEndIntegrationTests`): **`35/35` passed** (`0` fail/err/skip)
  - Workspace (`pnpm openapi:check`, `format:check`, `typecheck` `6/6`, `lint` `0/0`, sequential `test` **`460/460` across `104` files**, `build` `6/6`, `git diff --check`): **PASS**
  - Persistent PostgreSQL unchanged: **`070|70|0`**

---

### Checkpoint `10E.2` — Atomic Usage Counters & Resource Enforcement (`IMPLEMENTED_VERIFIED`)
- **Database Migration (`V071__usage_counters.sql` — pure LF):**
  - Created `public.usage_counters` (`UNIQUE (tenant_id, entitlement_key, period)`, `used_value >= 0`, allowed keys `'max_products'`, `'max_skus'`, `'feature_addons_enabled'`, `'feature_coupons_enabled'`, `'max_staff_seats'`, `'custom_domain_enabled'`, `'max_storage_bytes'`, `'max_monthly_orders'`, period `'LIFETIME'` or `'YYYY-MM'`), partial `product_images` expiry indexes (`idx_product_images_tenant_uploading_expiry`, `idx_product_images_global_uploading_expiry`), per-tenant `FORCE RLS`-safe backfill via `set_config('app.tenant_id', t_rec.id::text, true)`, `ENABLE` + `FORCE ROW LEVEL SECURITY`, `tenant_isolation_policy`, and `SELECT, INSERT, UPDATE` grants strictly to `app_runtime`.
- **Shared SPI & Core Quota Engine:**
  - `QuotaResource` (`com.commerceos.shared.entitlement`) and `UsageQuotaPort` (`reserveUnits`, `syncAndReserveUnits`, `releaseUnits`, `syncUsageBaseline`, `reserveStorageBytes`, `reconcileStorageBytes`, `reapStorageBytes`, `ensureDowngradeSafeAcceptSeat`, `enforceAnalyticsRetentionWindow`, `enforceCsvExportAllowed`, `canRemovePlatformBadge`).
  - `UsageCounterJdbcRepository`, `AuthoritativeUsageQuotaService` (`INSERT ... ON CONFLICT DO NOTHING` + `SELECT ... FOR UPDATE` serialization prior to domain mutation, `Math.multiplyExact(limitMb, 1_048_576L)` byte ceiling checks, tenant timezone `YYYY-MM` monthly period resolution, `80%` soft alert flag, analytics lookback validation, `feature_csv_exports` gate, `remove_platform_badge` resolution), and `UsageCounterReconciliationService` (`reconcileAllForTenant`).
- **Domain Enforcement & Security/Concurrency Hardening:**
  - `CatalogEntitlementPolicy`, `ProductService` (archives release `-1 product` & `-activeSkuCount`), `VariantService` (`initialActive` & `active` toggles), `AddonService` (`initialActive` & `active` toggles), `MediaService` (`initiateUpload` expires stale & reserves bytes, `persistUploadCompletion` signed delta & preserves `verifiedSizeBytes`, `finalizePublishedDerivative` derivative byte adjustment, `markContentRejected` releases bytes, `reapExpiredUploadingMedia` called by `RetentionCoordinator`), `StaffAdministrationService` & `RbacJdbcRepository` (expires stale invitations, `ensureDowngradeSafeAcceptSeat` allows downgrade-compliant replacements while blocking net over-cap accepts, revoke frees seats), `CouponService` (`createCoupon` & `updateCoupon` status transitions), `MerchantDomainService` (`registerCustomDomain` & `disconnectCustomDomain` — also fixed a real PostgreSQL `FOR KEY SHARE` -> `FOR UPDATE` lock-upgrade deadlock by locking `tenants` `FOR UPDATE` before `requireAuthorizedActiveOrRestrictedInTransaction`), `CheckoutOrderService` (`MONTHLY_ORDERS` atomic reservation on fresh commercial `is_test = false` orders, excluding idempotent replays & onboarding `TEST` orders), `MerchantAnalyticsQueryService`, `MerchantExportService`, and `StorefrontReadService`/`StorefrontPreviewService`/`StorefrontDtos` (`showPlatformBadge`) + `StorefrontFooter.tsx` (`showPlatformBadge !== false`).
- **Verification Results:**
  - New `UsageQuotaEnforcementAndConcurrencyIntegrationTests`: **`4/4` passed** (concurrent product/SKU/addon/coupon/staff/custom-domain/monthly-order/storage races with zero overshoot, downgrade non-deletion & zero-drift reconciliation, stale upload/invite reapers, `isTest` order exemption, analytics retention lookbacks, CSV export gate, dynamic storefront badge).
  - Post-edit backend Spotless (`1007` Java + `8` format files), Checkstyle (`0` violations), and targeted regression suites (`224/224` across targeted suites including `OpenApiContractSyncTest` `1/1`, `PostgresRlsAndContextIsolationIntegrationTest` `86/86` across `85 FORCE RLS` tables, `PostgresRolesAndFlywayIntegrationTest` `9/9`, `PopulatedV042ToV043UpgradeIntegrationTest` with V071 backfill verification, `ModuleArchitectureTests` `2/2`, catalog/checkout/domain/export/analytics/self-service/storefront suites): **PASS**.
  - OpenAPI (`pnpm openapi:check`): zero drift (`StorefrontConfigResponse.showPlatformBadge` synced to `openapi.json` & `@commerceos/api-client`).
  - Workspace (`pnpm format:check`, `pnpm typecheck` `6/6`, `pnpm lint` `0/0`, sequential Vitest **`461/461` across `104` files**, `pnpm build` `6/6`): **PASS**.
  - Persistent PostgreSQL unchanged: **`070|70|0`**.
