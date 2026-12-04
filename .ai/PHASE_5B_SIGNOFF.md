# CommerceOS — Phase 5B Sign-Off (Coupons & Race-Safe Counters)

- **Status:** **PHASE 5B ENGINEERING GATES PASSED — MANUAL BRANCH PROTECTION REQUIRED**
- **Implementation Checkpoint:** `3f4dc106753d4e6ed4cb3de9200ecb7bce59c5b7` (CI Run [`47285325260`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/47285325260) `5/5` `success`: `Workflow, Secret & Repo Hygiene` `144880505308`, `Backend Quality & PostgreSQL Tests` `144880505739`, `Frontend Quality, Types, Tests & Build` `144880505774`, `OpenAPI Contract & Client Drift` `144880505849`, `SCA, SBOM & Container Security` `144883001119`)
- **Base Phase 5A Checkpoints:** Implementation `1211b5eb1253feec621b822f2010df6f6b31875f` (CI [`47262885801`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/47262885801) `5/5` `success`) / Closure `c9fe1ec12ed5d4eceb26f3cc9b39156c3a3f08be` (CI [`47264198423`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/47264198423) `5/5` `success`)
- **Branch / Governance:** `main` (`protected: false`; `0` rulesets; manual owner branch protection required)
- **Date:** `2026-12-04`

---

## 1. Architecture, Module Boundaries & Pre-Closure Audit (Audits A–M)

| Domain Area | Implemented Contracts & Components | Verified Boundaries & Guarantees |
|---|---|---|
| **Module Ownership (`checkout`, `tenancy`, `catalog`, `customers`)** | Preserved the 11+1 Spring Modulith DAG (`ApplicationModules.verify()` + ArchUnit `1.5.1`). `checkout :: application` exports `CouponEvaluator`, `CouponReservationPort`, `CouponService`, `CouponDtos`, `CouponCounterReconciliationService`; `checkout :: domain` exports `Coupon`, `PromotionRule`, `CouponCounter`, `CouponRedemption`, `CouponDiscountType`, `CouponStatus`, `CouponRedemptionState`, `PromotionRuleType`, `CouponInputPolicy`, `PromotionEvaluationPolicy`, `CouponOperationIdentity`; `tenancy` exports `WorkspacePermission.COUPON_MANAGE` (`OWNER`/`MANAGER` only); `catalog` exposes batched collection/target verification (`findPublishedCollectionIdsByProductIds`, `findExistingNonArchivedProductIds`, `findExistingNonArchivedCollectionIds`); `customers` exposes `findCustomerLockedForShare` (`FOR SHARE`) and `CustomerPrivacyParticipant.exportCustomerData`. | Zero dependency cycles (`customers` never depends on `checkout`); zero premature `carts`, `checkout_quotes`, `orders`, `payments`, or UI code; `FailClosedEntitlementChecker` preserved untouched until Phase `10E`. |
| **Database Schema & Isolation (`V033`–`V034`)** | Forward-only `V033__coupons_and_promotion_rules.sql` (checksum `1760958017`) and `V034__coupon_counters_and_redemptions.sql` (checksum `1192614715`), pure LF. `coupons` enforces normalized uppercase code regex (`uk_coupons_tenant_active_code` partial unique on `DRAFT`/`ACTIVE`), mutually exclusive `FIXED`/`PERCENTAGE`/`FREE_SHIPPING` config, `per_customer_cap -> verified_customer_required` consistency, `FORCE RLS`, and `SELECT, INSERT, UPDATE` grants (`0` `DELETE`). `promotion_rules` enforces `INCLUDE_*`/`EXCLUDE_*` target uniqueness and composite tenant FKs (`products`, `collections`, `coupons`), `FORCE RLS`, `SELECT, INSERT, UPDATE, DELETE`. `coupon_counters` (`GLOBAL`/`CUSTOMER`, additive `overage_redeemed_count` for `ADR-011`) and `coupon_redemptions` (`RESERVED`/`REDEEMED`/`RELEASED`/`EXPIRED`, `operation_key` unique, HMAC-SHA256 `request_hash`, snapshot columns, `uk_coupon_redemptions_active_order`, partial expiry `idx_coupon_redemptions_expiry`, `anonymized_at`, deferred `order_id`) enforce `FORCE RLS` and zero `DELETE`. | All `V001`–`V032` checksums preserved (`34` total migrations; `V032` `-622452309`); all `40/40` tenant-scoped tables enforce `FORCE RLS`. |
| **Single-Snapshot Evaluation & 2-Pass Pricing Integration** | Shares one `REPEATABLE READ` read-only snapshot (`AuthoritativePricingService`) with `PricingCalculator`: pass 1 prices baseline merchandise & add-ons, `PromotionEvaluationPolicy.evaluate` filters eligible lines (`EXCLUDE_*` overrides `INCLUDE_*`; `appliesToAll=true` honors exclusions), checks schedule `[validFrom, validUntil)`, customer active & email-verified status, and `minSubtotalPaise`, computes `FIXED` (`min(configured, eligible)`) or `PERCENTAGE` (`BigDecimal` `HALF_UP`, `maxDiscountPaise` cap), and pass 2 invokes `PurePricingEngine.recalculateWithOrderDiscount(...)` strictly in memory over Pass 1's resolved baseline (zero extra DB catalog/tax queries inside `READ COMMITTED` `reserve`). | Single coupon per order enforced (`evaluateSingleCodeSelection`); `FREE_SHIPPING` explicitly rejected until Phase `5D`; zero capacity consumed during read-only evaluation. |
| **Race-Safe Reservation, Lock Protocol & Expiry** | Enforces global lock order `tenants (FOR SHARE) -> pg_advisory_xact_lock(tenant, opKey) -> customers (FOR SHARE) -> coupons (FOR UPDATE) -> coupon_counters (GLOBAL then CUSTOMER FOR UPDATE) -> coupon_redemptions (FOR UPDATE)`. Supports idempotent `operationKey` replay (`409 CONFLICT` on canonical HMAC-SHA256 payload mismatch or distinct guest `actorId`; `404 NOT_FOUND` anti-IDOR on cross-customer mismatch), DB `clock_timestamp()` TTL expiry (`5..30` min), immutable historical snapshots, atomic capacity release (`RESERVED -> RELEASED`), single-row `REQUIRES_NEW` worker expiry (`FOR UPDATE SKIP LOCKED` via `@Profile("worker")` `WorkerCouponExpiryScheduler`), and `REPEATABLE READ` missing-counter + drift reconciliation (`CouponCounterReconciliationService`). | Zero `usage_cap` / `per_customer_cap` oversubscription and zero SQLSTATE `40P01` deadlocks across `8/8` stress runs (`5/5` pre-audit + `3/3` post-audit); outer TX rollback with `InventoryReservationPort` reverts both stock & coupon holds atomically. |
| **Security, Probe Rate Limiting & DPDP Privacy** | `RedisCouponProbeRateLimiter` hashes keys (`HMAC`/`SHA-256`), isolates tenants, ignores spoofed `X-Forwarded-For` when untrusted, enforces `429 RATE_LIMIT_EXCEEDED` with `Retry-After`, and fails closed (`503 AUTH_INFRASTRUCTURE_UNAVAILABLE`) on Redis outage under `OutagePolicy.FAIL_CLOSED`. `CouponCustomerPrivacyParticipant` exports own `coupon_redemptions` via `PersonalDataExportResponse.additionalModuleData` and atomically anonymizes `customer_id`, `verified_customer_key` (`erased:<hmac>`), and `request_hash` (`sha256('erased|' || id || '|' || erasedSeed)`) on DPDP erasure while retaining `redeemed_count` and counter reconciliation integrity. | Verified across `CouponLifecycleAndApiIntegrationTest`, `CouponSecurityAndAuditClosureIntegrationTest`, `PrivacyAndAnonymizationIntegrationTest`, and DPDP anonymization-vs-reserve lock serialization race. |

### 1.1 Pre-Closure Technical Audit Summary (Audits A–M)

**Confirmed Defects Remediated During Closure Audit (6):**
1. **Audit 7.2 — Pre-Cap Historical Usage Gap (`CouponReservationService`):** Reservation previously skipped maintaining `CUSTOMER` counters when `verifiedCustomerRequired == false && perCustomerCap == null`, allowing an uncapped coupon later tightened via `PATCH` to ignore prior customer redemptions. Fixed to always upsert/lock/increment `CUSTOMER` counters whenever `customerId != null && emailVerified` (never fabricating customer counters for guests or unverified emails), passing nullable `perCustomerCap`.
2. **Audit 5.2, 5.3, Audit I — Disjoint-Coupon `operationKey` Race, Canonical Payload Completeness, Guest Replay Auth, & DPDP `request_hash` Pseudonymization (`CouponOperationIdentity`, `CouponRedemptionJdbcRepository`, `CouponReservationService`, `CouponCustomerPrivacyParticipant`):** Added transaction-scoped `pg_advisory_xact_lock(hashtextextended('coupon-op:' || tenantId || ':' || opKey, 0))` before counter mutations; extended canonical payload hash to include `ownerScope`, `pricingMode`, `destinationAddressId`, `destinationStateCode`, and sorted item add-ons (`CanonicalAddonFingerprint`), keyed via `CheckoutCursorCodec.hmacHex`; required non-blank `actorId` for guests and enforced `Objects.equals(existing.customerId(), callerCustomerId)` (`404 NOT_FOUND` cross-actor, `409 CONFLICT` second guest with different `actorId` without leaking Guest A's `CouponReservationResult`); and overwrote `request_hash` with salted per-row SHA-256 during DPDP erasure.
3. **Audit 9.2 & 6.2 — Lock-Wait DPDP Anonymization Race vs Terminal Replay & `RESERVED` Order Binding (`CouponReservationService`):** Replaced `orElseThrow` counter lookup in `redeem`/`release` with `resolveLockedCustomerCounter` (`Optional<CouponCounter>`) so terminal rows anonymized concurrently (`cust:... -> erased:...`) do not throw `500`, and validated `orderId` match on locked `RESERVED` rows before state transitions.
4. **Audit 10.1–10.3 — Pass-2 Pricing Snapshot Consistency (`PurePricingEngine`, `CouponEvaluationService`):** Added `PurePricingEngine.recalculateWithOrderDiscount(PricingResult baseline, long orderDiscountPaise, String trustedDiscountReference, Set<String> eligibleLineIds)` so Pass 2 operates strictly over Pass 1's already-resolved baseline in memory inside `READ COMMITTED` reservation TXs, preventing torn mid-TX catalog/tax reads.
5. **Audit 15 — Missing Counter Drift Detection (`CouponCounterReconciliationService`, `CouponRedemptionJdbcRepository`):** Flagged `MISSING_GLOBAL_COUNTER` when the `GLOBAL` counter row is absent alongside redemptions, and reconciled the union of `customerCounters` keys and `summarizeDistinctCustomerKeysByCoupon` keys so missing `CUSTOMER` rows flag `MISSING_CUSTOMER_COUNTER`.
6. **Audit 14 — Conflicting Partial-Update Flags & Unverified Override (`CouponService`):** Rejected conflicting `clear*` + non-null field payloads (`CONFLICTING_FIELDS`) and explicit `verifiedCustomerRequired=false` alongside non-null `perCustomerCap`.

**Concerns Confirmed Not to Be Defects & Explicit Architecture Policies:**
- **DPDP Counter & Hash Retention:** `coupon_counters` (`CUSTOMER`) and `coupon_redemptions` retain `erased:<hmac>` keys and salted SHA-256 `request_hash` values because `app_runtime` holds zero `DELETE` privilege (`V034`) and historical counter accounting (`usage_cap` & reconciliation) must remain exact without linking back to PII or re-registered accounts.
- **Archived Code Reuse & Replay Identity:** Partial unique index `uk_coupons_tenant_active_code` permits reusing an `ARCHIVED` code cleanly; `coupon_counters` and `coupon_redemptions` reference immutable `coupon_id` (`UUID`), and cross-coupon `operationKey` collisions serialize cleanly behind `pg_advisory_xact_lock` returning `409 CONFLICT`.
- **Campaign Expiration vs Hold TTL:** Coupon validity (`valid_until <= now`) blocks new reservations while allowing already-committed `RESERVED` holds (`5..30` min DB `clock_timestamp()` TTL) to complete within their hold window until expired by worker or inline check.
- **`ADR-011` Additive Overage Separation:** `coupon_counters.redeemed_count` counts ordinary `REDEEMED` rows (`overage_flag = false`), whereas `overage_redeemed_count` strictly counts additive late-capture `REDEEMED` rows (`overage_flag = true`); zero ordinary cap bypass exists in Phase `5B`.
- **Single Tenant Audit Record per Mutation:** `CouponService` emits exactly one `AuditRecorder` entry per coupon lifecycle/CRUD mutation (`COUPON_CREATED`, `COUPON_UPDATED`, `COUPON_ACTIVATED`, `COUPON_DEACTIVATED`, `COUPON_ARCHIVED`), rolling back atomically on transaction abort.

---

## 2. Database, Persistent Upgrade & Verification Evidence

- **Full Backend Verification (`mvnw -f apps/backend/pom.xml -B -ntp clean verify`):** **`398/398`** tests passed across **`57` suites** (`0` failures, `0` errors, `0` skipped), `0` Checkstyle violations, `458` Java + `7` format Spotless files clean, `ModuleArchitectureTests` (`2/2`), `OpenApiContractSyncTest` (`1/1`), `PostgresRolesAndFlywayIntegrationTest` (`7/7`, `34` migrations), `PostgresRlsAndContextIsolationIntegrationTest` (`43/43`, `40` `FORCE RLS` tables), `CatalogMigrationUpgradeIntegrationTest` (`1/1`, `V032 -> V034`), `CouponSecurityAndAuditClosureIntegrationTest` (`5/5`), CycloneDX SBOM `apps/backend/target/bom.json` (`181` components).
- **Concurrency Stress Verification (`CouponConcurrencyAndExpiryIntegrationTest`):** **`8/8`** consecutive iterations (`5` pre-audit + `3` post-audit, `6/6` tests per iteration covering all 17 concurrency scenarios + `@Profile("worker")` exclusion + combined Inventory+Coupon TX rollback + DPDP anonymization race) passed with zero failures and zero SQLSTATE `40P01` deadlocks (`DEADLOCK_40P01_COUNT=0`).
- **Workspace & Contract Gates:** `pnpm openapi:generate` + `pnpm openapi:check` passed (zero drift across `openapi.json`, `index.ts`, `types.gen.ts`); `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck`, `pnpm lint`, `pnpm test` (`19/19` Vitest tests across `6` suites), `pnpm build` (`6` workspace packages), and `pnpm audit --audit-level=high` (`0` vulnerabilities) all passed cleanly.
- **Persistent Compose PostgreSQL Upgrade (`V032 -> V034`):**
  - Pre-upgrade backup written outside repo: `%LOCALAPPDATA%\Temp\commerceos-v032-backup.sql` (`490,486` bytes; `migrations_before=32`, `force_rls_before=36`, `v032_checksum=-622452309`, `tenants_before=2`, `products_before=2`).
  - `RUN_1`: migrated `032 -> 034` (`00:00.501s`), started cleanly in `17.065s`.
  - `RUN_2` (idempotent restart): validated `34` migrations (`00:00.115s`), logged `Schema "public" is up to date. No migration necessary.`, started in `15.124s`, returned `GET /actuator/health` HTTP `200` (`{"groups":["liveness","readiness"],"status":"UP"}`) and `GET /actuator/health/liveness` HTTP `200` (`{"status":"UP"}`).
  - Post-upgrade schema check: `migrations_after=34`, `force_rls_after=40`, `v032_checksum=-622452309` (untouched), `v033_checksum=1760958017`, `v034_checksum=1192614715`, `tenants_after=2`, `products_after=2`, `coupons_count=0`, `redemptions_count=0`, privileges `coupons`/`coupon_counters`/`coupon_redemptions`/`tax_rules` = `INSERT,SELECT,UPDATE` and `promotion_rules` = `DELETE,INSERT,SELECT,UPDATE`.
- **Operational Limitations & Remote CI Gates:** Local `clamav` container remains stopped intentionally (`3.5 GiB` Docker VM budget). `gitleaks v8.30.1`, `actionlint v1.7.12`, and `trivy v0.76.2` executed in GitHub Actions Run [`47285325260`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/47285325260) on `3f4dc106753d4e6ed4cb3de9200ecb7bce59c5b7` with all 5 jobs returning `success`. GitHub `main` branch protection remains `protected: false` (`0` rulesets; manual owner setup required). `FREE_SHIPPING` execution waits on Phase `5D`; `ADR-011` late-capture overage enforcement waits on Phase `6C`; full legal GST/DPDP signoff awaits CA/legal gate `R-05`.

---

## 3. Complete Phase 5B Acceptance Matrix (`5B-01`–`5B-165`)

### A. Baseline and Architecture

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-01` | Verified Phase 5A checkpoint inspected. | PASS | Inspected `c9fe1ec` (`47264198423`), `.ai/*` specs, `PHASE_5A_SIGNOFF.md`, and `V032` checksum `-622452309`. |
| `5B-02` | Existing PricingCalculator reused. | PASS | `CouponEvaluationService` delegates Pass 1 pricing to `AuthoritativePricingService` (`PricingCalculator` interface). |
| `5B-03` | Existing Money infrastructure reused. | PASS | `Coupon` / `PurePricingEngine` / `PromotionEvaluationPolicy` use `PricingMoneyArithmetic` & `Money.INR` (`long` paise, checked exact arithmetic). |
| `5B-04` | Existing tenant transactions reused. | PASS | `JdbcTenantTransactionExecutor` (`REPEATABLE READ` & `READ COMMITTED`) used across `CouponService`, `CouponEvaluationService`, `CouponReservationService`, `CouponExpiryProcessor`, `CouponCounterReconciliationService`. |
| `5B-05` | Existing authorization infrastructure reused. | PASS | `MerchantCouponController` guarded by `MerchantAuthorizationGuard` (`WorkspacePermission.COUPON_MANAGE`) & `MerchantWorkspaceFilter`; verified in `CouponLifecycleAndApiIntegrationTest`. |
| `5B-06` | Existing audit infrastructure reused. | PASS | `CouponService` calls shared `AuditRecorder.record(...)` (`audit_logs`); verified single entry per mutation & zero on rollback. |
| `5B-07` | Existing worker architecture reused. | PASS | `WorkerCouponExpiryScheduler` annotated `@Profile("worker")` using `@Scheduled`; absent in `api`/`test`, verified in `CouponConcurrencyAndExpiryIntegrationTest`. |
| `5B-08` | Existing module DAG preserved. | PASS | `ModuleArchitectureTests` (`2/2` via Spring Modulith `ApplicationModules.verify()` + ArchUnit `1.5.1`) passes with zero cycles. |
| `5B-09` | Applied migration checksums preserved. | PASS | `V001`–`V032` untouched (`V032` `-622452309`); verified in `PostgresRolesAndFlywayIntegrationTest` & persistent PG `DbValidate`. |
| `5B-10` | No duplicate authoritative pricing engine. | PASS | Pass 1 (`PricingCalculator`) & Pass 2 (`PurePricingEngine.recalculateWithOrderDiscount`) remain sole GST/total calculator. |

### B. Coupon Definitions and Promotion Rules

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-11` | Coupons persistence implemented. | PASS | `V033__coupons_and_promotion_rules.sql` (`coupons` table) & `CouponJdbcRepository`; verified in `CouponLifecycleAndApiIntegrationTest`. |
| `5B-12` | Promotion rules persistence implemented. | PASS | `V033` `promotion_rules` table & `CouponJdbcRepository`; verified via include/exclude product & collection tests. |
| `5B-13` | Tenant-scoped coupon identity enforced. | PASS | Composite `(tenant_id, id)` FK & `uk_coupons_tenant_active_code` + `FORCE RLS` verified cross-tenant in `PostgresRlsAndContextIsolationIntegrationTest`. |
| `5B-14` | Canonical coupon code normalization. | PASS | `CouponInputPolicy.normalizeCode` trims & uppercases (`a-z -> A-Z`); verified in `CouponDomainAndGoldenVectorsUnitTests`. |
| `5B-15` | Invalid coupon codes rejected. | PASS | Regex `^[A-Z0-9][A-Z0-9_-]{2,31}$` enforced in `CouponInputPolicy` & `chk_coupons_code_format`; invalid codes return `422`. |
| `5B-16` | Normalized uniqueness enforced. | PASS | Partial unique index `uk_coupons_tenant_active_code` blocks duplicate `DRAFT`/`ACTIVE` normalized codes while allowing `ARCHIVED` code reuse. |
| `5B-17` | Approved fixed discount supported. | PASS | `CouponDiscountType.FIXED` with `discount_amount_paise`; Golden Vectors `A`, `B` verified in `CouponDomainAndGoldenVectorsUnitTests`. |
| `5B-18` | Approved percentage discount supported. | PASS | `CouponDiscountType.PERCENTAGE` with `discount_rate_bps` (`1..10000`); Golden Vectors `C`, `D`, `J` verified. |
| `5B-19` | Invalid discount configurations rejected. | PASS | `chk_coupons_discount_config`, `CouponInputPolicy`, and `CouponService` reject mixed/zero/negative/out-of-range fields (`FREE_SHIPPING` disallowed in `5B`). |
| `5B-20` | Monetary overflow prevented. | PASS | DB `9_007_199_254_740_991` paise bounds + `PricingMoneyArithmetic` (`Math.*Exact`, `BigDecimal`); verified in domain tests. |
| `5B-21` | Approved coupon lifecycle implemented. | PASS | `DRAFT -> ACTIVE` (reversible via deactivate to `DRAFT`), `* -> ARCHIVED` (terminal, blocks updates), active code rename blocked; Golden Lifecycle & `CouponService` tests pass. |
| `5B-22` | Validity start boundary verified. | PASS | `validFrom` inclusive (`!now.isBefore(validFrom)`); Golden Vector `K` verified at exact boundary. |
| `5B-23` | Validity end boundary verified. | PASS | `validUntil` exclusive (`now.isBefore(validUntil)`); Golden Vector `K` & `CouponReservationService` verify rejection at `validUntil`. |
| `5B-24` | Product eligibility supported. | PASS | `INCLUDE_PRODUCT` / `appliesToAll`; verified in `CouponDomainAndGoldenVectorsUnitTests` & `CouponLifecycleAndApiIntegrationTest`. |
| `5B-25` | Collection eligibility supported. | PASS | `INCLUDE_COLLECTION` evaluated against `CatalogReadFacade.findPublishedCollectionIdsByProductIds`; Golden Vector `E` verified. |
| `5B-26` | Approved exclusion rules supported. | PASS | `EXCLUDE_PRODUCT` & `EXCLUDE_COLLECTION` override inclusions & `appliesToAll=true`; Golden Vectors `F`, `P` verified. |
| `5B-27` | Scoped product references enforced. | PASS | Composite FK `(tenant_id, product_id)` + `CatalogReadFacade.findExistingNonArchivedProductIds` reject cross-tenant/archived products `422`. |
| `5B-28` | Scoped collection references enforced. | PASS | Composite FK `(tenant_id, collection_id)` + `CatalogReadFacade.findExistingNonArchivedCollectionIds` reject cross-tenant/archived collections `422`. |
| `5B-29` | Minimum purchase policy verified. | PASS | `minSubtotalPaise` checked on net merchandise+add-on subtotal after line discounts; Golden Vectors `H`, `I` verified. |
| `5B-30` | Maximum discount policy verified where applicable. | PASS | `PERCENTAGE` `maxDiscountPaise` cap & `FIXED` cap at `eligibleBasisPaise`; Golden Vectors `B`, `D` verified. |
| `5B-31` | Stacking policy verified. | PASS | `BR-PROMO-01` single-coupon-per-order (`PromotionEvaluationPolicy.assertSingleCouponOnly`); Golden Vector `M` verified. |
| `5B-32` | Configured add-on pricing basis documented. | PASS | Net discounted merchandise + add-on line basis documented in `.ai/SYSTEM_ARCHITECTURE.md` & verified by Golden Vector `I`. |

### C. Customer Eligibility

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-33` | Trusted customer identity resolution. | PASS | Server resolves customer via `CustomerReadFacade.findCustomerLockedForShare` (`customers FOR SHARE`), never client assertions. |
| `5B-34` | Existing identity verification reused. | PASS | Uses `customers.shopper_identities` join (`emailVerified` via `CustomerReadFacade`); no duplicate verification store created. |
| `5B-35` | Per-customer cap requires approved verified identity. | PASS | DB CHECK `chk_coupons_per_customer_verified`, `CouponService`, `PromotionEvaluationPolicy`, and `CouponReservationService` require `customerId != null && emailVerified`. |
| `5B-36` | Unverified guest cap bypass rejected. | PASS | Guests or unverified emails fail with `COUPON_INVALID` whenever `perCustomerCap != null` or `verifiedCustomerRequired == true`; Golden Vectors `N`, `O` verified. |
| `5B-37` | Cross-tenant customer references rejected. | PASS | RLS + composite `(tenant_id, customer_id)` FK + `CustomerReadFacade` tenant filter reject foreign-tenant `customerId`. |
| `5B-38` | Disabled or anonymized customer policy enforced. | PASS | `CustomerStatus != ACTIVE` or anonymized identity fails eligibility (`COUPON_INVALID`); verified by Golden Vector `R` & DPDP race test. |
| `5B-39` | Guest-compatible coupon policy verified where applicable. | PASS | Coupons with `verifiedCustomerRequired=false && perCustomerCap=null` permit guests with non-blank `actorId` without fabricating customer counters. |
| `5B-40` | Client-provided verification flags not trusted. | PASS | Server DTOs accept no client verification/tier/price flags; server reads `CustomerReadFacade` exclusively. |

### D. Pricing Integration

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-41` | Trusted promotion evaluation contract implemented. | PASS | `CouponEvaluator` / `CouponEvaluationService` accepts authoritative tenant/cart/customer inputs only. |
| `5B-42` | Read-only evaluation does not consume capacity. | PASS | `@Transactional readOnly` `REPEATABLE READ` path uses non-locking `SELECT` (`findCustomerCounter`) with zero writes. |
| `5B-43` | Authoritative merchandise prices used. | PASS | `AuthoritativePricingService` loads catalog & variant/add-on prices from DB (`CouponEvaluationService` ignores client prices). |
| `5B-44` | Trusted collection membership used. | PASS | `CatalogReadFacade.findPublishedCollectionIdsByProductIds` supplies authoritative published collection memberships. |
| `5B-45` | Exact fixed discount arithmetic. | PASS | `min(discountAmountPaise, eligibleBasisPaise)` with integer paise arithmetic verified (`CouponDomainAndGoldenVectorsUnitTests`). |
| `5B-46` | Exact percentage arithmetic. | PASS | `(eligibleBasisPaise * rateBps) / 10_000` via `BigDecimal` verified in Golden Vectors `C`, `D`, `J`. |
| `5B-47` | Approved HALF_UP behavior. | PASS | `BigDecimal.divide(..., 0, RoundingMode.HALF_UP)` verified by Golden Vector `C` (`999.5 -> 1000`). |
| `5B-48` | Excluded lines receive zero coupon allocation. | PASS | `PurePricingEngine.recalculateWithOrderDiscount` restricts order-discount allocation to `eligibleLineIds`; Golden Vector `E` verified. |
| `5B-49` | Eligible discount basis validated. | PASS | Checks positive eligible subtotal >= `minSubtotalPaise`; Golden Vector `G`, `H` reject cleanly with `COUPON_INVALID`. |
| `5B-50` | Existing largest remainder allocation reused. | PASS | `PurePricingEngine` invokes Phase `5A` `LargestRemainderAllocator` with `BigInteger` remainders & deterministic `lineId` tie-break. |
| `5B-51` | Mixed GST recalculation verified. | PASS | Pass 2 recomputes per-line taxable value, CGST/SGST/UTGST/IGST on net discounted basis across mixed tax rates; Golden Vector `E` & Audit `G` verified. |
| `5B-52` | Final payable reconciles exactly. | PASS | `PricingResult` sum of line totals equals `grandTotalPaise` down to the exact paise (`CouponDomainAndGoldenVectorsUnitTests` & `CouponSecurityAndAuditClosureIntegrationTest`). |
| `5B-53` | Stable logical line identity preserved. | PASS | Pass 2 `recalculateWithOrderDiscount` preserves line IDs, HSN/tax rates, and original baseline metadata across lines. |
| `5B-54` | Input-order independence verified. | PASS | `CouponOperationIdentity` canonicalizes sorted line & add-on fingerprints; line-permutation test passes. |
| `5B-55` | Untrusted discount overrides rejected. | PASS | Public/cart evaluation ignores client totals/discounts; `PurePricingEngine` trusted-reference check verifies `trustedDiscountReference`. |
| `5B-56` | Pricing and eligibility snapshot consistency verified. | PASS | Pass 2 uses in-memory Pass 1 `PricingResult` (zero torn catalog/tax reads under `READ COMMITTED`), verified in `CouponSecurityAndAuditClosureIntegrationTest`. |

### E. Counters and Reservations

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-57` | Coupon counters persistence implemented. | PASS | `V034` `coupon_counters` table & `CouponCounterJdbcRepository` (`INSERT ON CONFLICT DO NOTHING` + `FOR UPDATE`). |
| `5B-58` | Coupon redemption persistence implemented. | PASS | `V034` `coupon_redemptions` table & `CouponRedemptionJdbcRepository` (`RESERVED`/`REDEEMED`/`RELEASED`/`EXPIRED`). |
| `5B-59` | Global counter uniqueness enforced. | PASS | Partial unique index `uk_coupon_counters_global` `(tenant_id, coupon_id) WHERE counter_scope = 'GLOBAL'`. |
| `5B-60` | Customer counter uniqueness enforced. | PASS | Partial unique index `uk_coupon_counters_customer` `(tenant_id, coupon_id, verified_customer_key) WHERE counter_scope = 'CUSTOMER'`. |
| `5B-61` | Concurrent counter initialization safe. | PASS | `upsertIfAbsent` uses `INSERT ... ON CONFLICT DO NOTHING` followed by `SELECT ... FOR UPDATE`; verified in 20-thread concurrency tests. |
| `5B-62` | Nonnegative counter constraints verified. | PASS | DB CHECKs `reserved_count >= 0`, `redeemed_count >= 0`, `overage_redeemed_count >= 0` + domain checks reject underflows. |
| `5B-63` | Counter overflow protection verified. | PASS | `Math.addExact` & checked increments in `CouponCounter` / `CouponCounterJdbcRepository` prevent signed overflow. |
| `5B-64` | CouponReservationPort implemented. | PASS | `CouponReservationService` implements `CouponReservationPort` (`reserve`, `redeem`, `release`). |
| `5B-65` | Global cap enforced under lock. | PASS | `GLOBAL` counter locked `FOR UPDATE`; rejects with `COUPON_CAP_REACHED` (`409`) when `reserved + redeemed >= usageCap`. |
| `5B-66` | Customer cap enforced under lock. | PASS | Verified `CUSTOMER` counter always tracked & locked `FOR UPDATE` when `customerId != null && emailVerified`; enforces `perCustomerCap`. |
| `5B-67` | Global and customer reservation atomicity. | PASS | Both counters & redemption row inserted/updated in one DB transaction (`CouponReservationService.reserveInTx`). |
| `5B-68` | Final global slot race verified. | PASS | `CouponConcurrencyAndExpiryIntegrationTest` 20-thread `usageCap=5` & final-slot races allow exact cap winners (`0` oversubscription). |
| `5B-69` | Final customer slot race verified. | PASS | 10-thread `perCustomerCap=1` race allows exact `1` winner and `9` `COUPON_CAP_REACHED`. |
| `5B-70` | Multi-slot contention verified. | PASS | 10+ thread contention across remaining multi-slot caps (`usageCap=5`) saturates cleanly at exact `5` without deadlocks. |
| `5B-71` | Global versus customer cap conflict atomicity. | PASS | When global passes (`>=1` slot) and personal fails (`perCustomerCap`), TX rolls back cleanly leaving `GLOBAL` untouched (`CouponConcurrencyAndExpiryIntegrationTest`). |
| `5B-72` | Two-tenant counter isolation verified. | PASS | Simultaneous same-code (`SAVE10`) stress across two tenants keeps independent counters & isolates RLS (`CouponConcurrencyAndExpiryIntegrationTest`). |
| `5B-73` | Trusted operation identity required. | PASS | Non-blank `operationKey` and trusted non-blank `actorId` for guests validated by `CouponReservationService`; empty/missing throws validation error. |
| `5B-74` | Identical reservation replay verified. | PASS | Same `operationKey`, matching canonical `request_hash`, matching `customerId`/`actorId` returns stored `CouponReservationResult` (`CouponLifecycleAndApiIntegrationTest`). |
| `5B-75` | Conflicting operation replay rejected. | PASS | Same `operationKey` with altered coupon/cart/scope/address/add-on/guest-`actorId` returns `409 CONFLICT`; verified across same & disjoint coupons in `CouponSecurityAndAuditClosureIntegrationTest`. |
| `5B-76` | Concurrent identical reservation verified. | PASS | 12-thread identical `operationKey` storm serializes on `acquireOperationLock` creating `1` row + `11` idempotent replays (`reserved=1`). |
| `5B-77` | Replay after mutable coupon configuration verified. | PASS | Replay validates original `request_hash` & returns original snapshot cleanly even after subsequent coupon `PATCH`/pause/archive (`CouponSecurityAndAuditClosureIntegrationTest`). |
| `5B-78` | Replay does not increment counters twice. | PASS | Idempotent replay short-circuits before counter mutation; `reserved_count` remains `1`. |
| `5B-79` | Replay does not extend reservation expiration. | PASS | Replay returns original persisted `expiresAt` timestamp unchanged. |
| `5B-80` | Replay does not reopen terminal reservations. | PASS | Replaying `operationKey` whose row is `REDEEMED`/`RELEASED`/`EXPIRED` does not reopen `RESERVED` state; tested in `CouponLifecycleAndApiIntegrationTest`. |

### F. Redemption, Release and Expiry

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-81` | Approved redemption transition implemented. | PASS | `CouponReservationService.redeem` transitions `RESERVED -> REDEEMED` when `clock_timestamp() < expires_at` (`orderId` consistency enforced). |
| `5B-82` | Redemption transfers reserved usage correctly. | PASS | Atomically decrements `reserved_count -= 1` and increments `redeemed_count += 1` across `GLOBAL` + `CUSTOMER` counters. |
| `5B-83` | Redemption replay does not double-consume. | PASS | Repeated `redeem` on same `REDEEMED` reservation returns existing `REDEEMED` state idempotently (`orderId` conflict -> `409`). |
| `5B-84` | Explicit release implemented. | PASS | `CouponReservationService.release` transitions `RESERVED -> RELEASED` with `release_reason` & `released_at`. |
| `5B-85` | Release restores correct capacity. | PASS | Decrements `reserved_count -= 1`, frees active order slot, allowing subsequent checkout to consume released capacity; Golden Lifecycle verified. |
| `5B-86` | Release replay does not double-decrement. | PASS | Repeated `release` on `RELEASED` or `EXPIRED` row returns idempotently without decrementing counters again. |
| `5B-87` | Terminal-state conflicts handled. | PASS | `redeem` on `RELEASED`/`EXPIRED` throws `409`; `release` on `REDEEMED` throws `409`; different `orderId` conflicts return `409`. |
| `5B-88` | Database-clock expiration implemented. | PASS | `CouponReservationService` & `CouponExpiryProcessor` compare against PostgreSQL `clock_timestamp()` (not JVM wall clock). |
| `5B-89` | Exact expiry boundary verified. | PASS | Strictly expired when `expires_at <= clock_timestamp()`; Golden Lifecycle verifies inline & boundary expiration. |
| `5B-90` | Ordinary expired reservation redemption rejected. | PASS | `redeem` on `RESERVED` row where `clock_timestamp() >= expires_at` transitions it inline to `EXPIRED`, restores counters, and rejects with `COUPON_INVALID` (`409`). |
| `5B-91` | Expiration restores global capacity. | PASS | Expiry atomically decrements `GLOBAL` `reserved_count -= 1`; Golden Lifecycle & worker tests verify freed slot reusable. |
| `5B-92` | Expiration restores customer capacity. | PASS | Expiry atomically decrements `CUSTOMER` `reserved_count -= 1` when customer counter exists; verified cleanly. |
| `5B-93` | Multiple-worker expiry verified. | PASS | 3 parallel threads calling `CouponExpiryProcessor.expireBatch` (`FOR UPDATE SKIP LOCKED`) expire 12 holds once each with zero double-decrements. |
| `5B-94` | Worker restart/retry safety verified. | PASS | Individual `REQUIRES_NEW` per-row expiry commits independently; crashed/restarted workers skip processed rows cleanly & retry transient failures cleanly. |
| `5B-95` | Worker tenant context cleanup verified. | PASS | `JdbcTenantTransactionExecutor` clears `cos.tenant_id` on transaction exit; `TenantRlsAndPoolReuseIntegrationTest` & worker tests verify zero pool contamination. |
| `5B-96` | Tenant continuity policy verified. | PASS | `CouponExpiryProcessor` processes expired holds across active tenants without requiring storefront traffic (`WorkerCouponExpiryScheduler` cursor rotation). |
| `5B-97` | Redemption versus release race verified. | PASS | Row lock on `coupon_redemptions` serializes `redeem` vs `release` cleanly in `CouponConcurrencyAndExpiryIntegrationTest` (`1` terminal winner, `1` `409`). |
| `5B-98` | Redemption versus expiry race verified. | PASS | Row lock serializes `redeem` vs worker expiry cleanly; never produces negative counter or double-decrement. |
| `5B-99` | Counter reconciliation implemented. | PASS | `CouponCounterReconciliationService.reconcileCouponCounters` executes in `REPEATABLE READ` TX comparing counters vs `coupon_redemptions` sums. |
| `5B-100` | Reconciliation detects actual drift. | PASS | Detects counter mismatch (`RESERVED`/`REDEEMED`/`OVERAGE`), `MISSING_GLOBAL_COUNTER`, & union-keyed `MISSING_CUSTOMER_COUNTER`; verified in lifecycle & audit closure tests. |

### G. Merchant APIs and Security

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-101` | Merchant coupon listing implemented. | PASS | `GET /api/v1/merchant/coupons` supports cursor pagination & `status`/`discountType`/`q` filters; tested in `CouponLifecycleAndApiIntegrationTest`. |
| `5B-102` | Merchant coupon creation implemented. | PASS | `POST /api/v1/merchant/coupons` returns `201 Created`, `ETag`, `Cache-Control: no-store`. |
| `5B-103` | Merchant coupon detail implemented. | PASS | `GET /api/v1/merchant/coupons/{couponId}` returns full coupon + rule targets + counters + `ETag`. |
| `5B-104` | Merchant coupon mutation implemented. | PASS | `PATCH /api/v1/merchant/coupons/{couponId}` supports rule/cap/window/metadata updates, rejecting contradictory clear flags & invalid overrides (`422`). |
| `5B-105` | Approved lifecycle management implemented. | PASS | `POST .../activate`, `POST .../deactivate`, `DELETE ...` (soft archive to `ARCHIVED`); validated transitions enforced. |
| `5B-106` | Optimistic concurrency verified. | PASS | Strong numeric `If-Match` required on mutating endpoints; missing/stale returns `412 PRECONDITION_FAILED` (tested in `CouponLifecycleAndApiIntegrationTest`). |
| `5B-107` | Cap reduction policy verified. | PASS | `CouponService` rejects reducing `usageCap` below `global.reserved + redeemed`, or `perCustomerCap` below `max(customer.reserved + redeemed)` (`409`). |
| `5B-108` | Cap reduction versus reservation race verified. | PASS | Cap update locks `coupons FOR UPDATE` (serializing behind `reserve` counter reads/writes); tested concurrently in `CouponConcurrencyAndExpiryIntegrationTest`. |
| `5B-109` | Actual role permission matrix verified. | PASS | `COUPON_MANAGE` restricted to `OWNER` & `MANAGER`; `CATALOG`/`FULFILMENT`/`FINANCE`/`SUPPORT` rejected `403`, dynamic role downgrade enforced in `CouponSecurityAndAuditClosureIntegrationTest`. |
| `5B-110` | Shopper mutation rejected. | PASS | Shopper cookie/actor rejected on `/api/v1/merchant/coupons/**` (`403` / audience mismatch). |
| `5B-111` | Platform/support restrictions preserved. | PASS | Platform users without tenant grant rejected cleanly; verified against merchant endpoints. |
| `5B-112` | CSRF protections verified. | PASS | Missing/invalid `X-CSRF-Token` or wrong `Origin` rejected (`403 CSRF_INVALID`/`ORIGIN_REJECTED`) in `CouponSecurityAndAuditClosureIntegrationTest`. |
| `5B-113` | Cross-tenant API access rejected. | PASS | Foreign tenant `X-Tenant-Id` returns `403`, own-tenant lookup of Tenant B coupon ID returns `404` (`CouponLifecycleAndApiIntegrationTest`). |
| `5B-114` | Customer ownership enforced where applicable. | PASS | Replay across different `customerId` returns `404` anti-IDOR; different guest `actorId` returns `409 CONFLICT` without leaking result; DPDP export scoped strictly to authenticated owner. |
| `5B-115` | Parameterized SQL verified. | PASS | All `Coupon*JdbcRepository` queries use Spring `JdbcClient` named bind parameters (`:tenantId`, etc.) + `ESCAPE '\'` for `LIKE`; SQLi probe verified harmless. |
| `5B-116` | Stable bounded pagination. | PASS | `limit` clamped/validated (`1..100`), deterministic `(created_at DESC, id DESC)` keyset cursor pagination verified across multi-page list test. |
| `5B-117` | Cursor tamper protection. | PASS | `CheckoutCursorCodec` signs cursors with HMAC-SHA256; bit-flipped cursor rejected `400 INVALID_REQUEST` in `CouponLifecycleAndApiIntegrationTest`. |
| `5B-118` | Cursor tenant/filter binding. | PASS | HMAC payload binds `tenantId` & query filter fingerprint (`status|discountType|q`); cross-tenant or altered-filter cursor reuse rejected `400`. |
| `5B-119` | Required audit records persisted. | PASS | `CouponService` writes 1 structured `audit_logs` record (`COUPON_CREATED`/`UPDATED`/`ACTIVATED`/`DEACTIVATED`/`ARCHIVED`) per mutation with sanitized metadata. |
| `5B-120` | Audit rollback consistency verified. | PASS | Triggered exception rolls back TX so zero `audit_logs` rows persist (`CouponSecurityAndAuditClosureIntegrationTest`). |
| `5B-121` | Coupon probe rate-limiting mechanism implemented. | PASS | `RedisCouponProbeRateLimiter` (`CheckoutSecurityConfigurer` + atomic Lua script) bounds coupon evaluation probes per tenant+actor/IP. |
| `5B-122` | Approved probe security policy verified. | PASS | Untrusted `X-Forwarded-For` ignored, tenant buckets isolated, `429` + `Retry-After` emitted, Redis timeout fails closed `503 AUTH_INFRASTRUCTURE_UNAVAILABLE`. |
| `5B-123` | Enumeration-sensitive metadata protected. | PASS | Unmatched coupon codes return generic `COUPON_INVALID`; rate-limit keys HMAC-hashed; error responses reveal zero cap/customer counts. |

### H. Transactions and Future Integration

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-124` | Global lock ordering documented. | PASS | Documented in `.ai/SYSTEM_ARCHITECTURE.md`, `.ai/SECURITY_ARCHITECTURE.md`, and Section 5 below (`tenants -> opKey advisory -> customers -> coupons -> coupon_counters -> coupon_redemptions -> inventory...`). |
| `5B-125` | Implicit foreign-key locks assessed. | PASS | Shared parent FKs (`tenants`, `customers`, `coupons`) take PostgreSQL `FOR KEY SHARE` on child inserts; parent mutations (`tenants`/`customers`/`coupons`) ordered upstream so child writes never invert locks into `40P01`. |
| `5B-126` | Ordinary operations participate in legitimate outer transaction. | PASS | `JdbcTenantTransactionExecutor` supports joining active tenant transaction seamlessly while `WorkerCouponExpiryScheduler` isolates row expiry (`REQUIRES_NEW`). |
| `5B-127` | Outer transaction rollback verified. | PASS | Simulated outer exception after `CouponReservationPort.reserve` rolls back counter increment & redemption insert (`CouponConcurrencyAndExpiryIntegrationTest`). |
| `5B-128` | Combined inventory/coupon rollback verified. | PASS | Outer TX reserving stock + coupon rolls back completely leaving `0` `stock_reservations` & `0` `coupon_redemptions` when trailing exception occurs. |
| `5B-129` | Coupon failure rolls back preceding inventory reservation. | PASS | Preceding `InventoryReservationPort.reserve` hold rolls back cleanly when subsequent `CouponReservationPort.reserve` throws `COUPON_CAP_REACHED`. |
| `5B-130` | No unexpected deadlocks in tested scenarios. | PASS | `DEADLOCK_40P01_COUNT=0` across all `8/8` stress runs (`5/5` pre-audit + `3/3` post-audit) of `CouponConcurrencyAndExpiryIntegrationTest` & closure suite. |
| `5B-131` | Coupon configuration changes remain concurrency-safe. | PASS | Concurrent `PATCH` rule/status/cap changes vs `reserve`/`evaluate` tested cleanly with zero torn reads or deadlocks. |
| `5B-132` | Future Phase 5C evaluation integration documented. | PASS | Deferred cross-phase contract for cart-level preview via `CouponEvaluator` documented in Section 4 below. |
| `5B-133` | Future Phase 5D quote integration documented. | PASS | `FREE_SHIPPING` execution & quote hash integration (`checkout_quotes`) documented in Section 4 below. |
| `5B-134` | Future Phase 6A atomic checkout integration documented. | PASS | Deferred composite FK `coupon_redemptions.order_id -> orders(tenant_id, id)` & checkout TX orchestration documented in Section 4 below. |
| `5B-135` | Phase 6A outer transaction consistency obligation documented. | PASS | Strict cross-module lock acquisition order (`Coupon` before `Inventory` or explicit lock rank) & atomic rollback obligation documented in Section 5. |
| `5B-136` | Future payment retry requirements documented. | PASS | `operationKey` / active-order uniqueness & hold TTL renewal/re-reserve contract for Phase `6B` payment retry documented in Section 4. |
| `5B-137` | Future audited late-capture overage requirement documented. | PASS | `ADR-011` additive `overage_flag` + `overage_redeemed_count` contract for Phase `6C` webhook recovery documented in Section 4. |
| `5B-138` | No unrestricted ordinary cap bypass introduced. | PASS | `CouponReservationService` strictly blocks over-cap reservation; no public or ordinary internal API can increment `overage_redeemed_count` in Phase `5B`. |

### I. Privacy and Persistence

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-139` | Customer privacy participant requirements inspected. | PASS | Reviewed `customers :: CustomerPrivacyParticipant` SPI (`onCustomerAnonymize` + `exportCustomerData`); `PrivacyAndAnonymizationIntegrationTest` verified. |
| `5B-140` | Applicable coupon personal-data propagation implemented. | PASS | `CouponCustomerPrivacyParticipant` registered in `checkout :: internal.privacy`, releasing `RESERVED` holds and erasing PII cleanly. |
| `5B-141` | Applicable export coverage verified. | PASS | `GET /api/v1/storefront/privacy/export` includes `"coupon_redemptions"` array scoped exclusively to caller (`PrivacyAndAnonymizationIntegrationTest`). |
| `5B-142` | Historical accounting preserved during approved anonymization. | PASS | DPDP erasure preserves `GLOBAL` & `CUSTOMER` `redeemed_count`, converts keys to `erased:<hmac>`, nulls `customer_id`, sets `anonymized_at`, overwrites `request_hash` with salted SHA-256; reconciliation stays `healthy=true`. |
| `5B-143` | Unnecessary PII not duplicated. | PASS | `coupon_redemptions` stores zero email/name/phone/address columns (`customer_id` nullable UUID + HMAC key + immutable monetary/code snapshot only). |
| `5B-144` | Anonymization versus reservation race verified. | PASS | `customers FOR SHARE` (reserve) vs `customers FOR UPDATE` (privacy) serializes cleanly without deadlock & rejects post-erasure reserve (`CouponConcurrencyAndExpiryIntegrationTest`). |
| `5B-145` | New tenant tables enforce RLS. | PASS | `V033` & `V034` enable RLS with `cos.tenant_id` tenant policy across `coupons`, `promotion_rules`, `coupon_counters`, `coupon_redemptions`. |
| `5B-146` | FORCE RLS verified. | PASS | `40/40` tenant tables enforce `FORCE ROW LEVEL SECURITY`, asserted in `PostgresRlsAndContextIsolationIntegrationTest` (`43/43`) & persistent PG. |
| `5B-147` | Scoped foreign keys verified. | PASS | Composite `(tenant_id, ...)` FKs tie `promotion_rules`, `coupon_counters`, and `coupon_redemptions` strictly within same `tenant_id`. |
| `5B-148` | Missing tenant context fails closed. | PASS | Missing `cos.tenant_id` returns empty/fail-closed query behavior & `TenantContextHolder` throws outside TX (`PostgresRlsAndContextIsolationIntegrationTest`). |
| `5B-149` | Runtime privileges verified. | PASS | `app_runtime` verified with zero `DELETE`/`TRUNCATE` on `coupons`/`coupon_counters`/`coupon_redemptions`, zero DDL/owner privileges (`PostgresRolesAndFlywayIntegrationTest` & persistent PG). |
| `5B-150` | Connection pool isolation preserved. | PASS | Pooled `HikariCP` connections reset `cos.tenant_id` cleanly across sequential tenant requests (`TenantRlsAndPoolReuseIntegrationTest` `3/3`). |

### J. Verification and Documentation

| ID | Exact Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5B-151` | Golden promotion vectors verified. | PASS | All 18 Golden Vectors `A`–`R` pass deterministically in `CouponDomainAndGoldenVectorsUnitTests`. |
| `5B-152` | Golden lifecycle scenarios verified. | PASS | All 10 Golden Lifecycle Scenarios `A`–`J` pass end-to-end against PostgreSQL in `CouponLifecycleAndApiIntegrationTest`. |
| `5B-153` | Deterministic concurrency stress runs passed. | PASS | `8/8` consecutive runs (`5/5` pre-audit + `3/3` post-audit × `6/6` tests covering Scenarios 1–17) passed with `0` deadlocks (`40P01`). |
| `5B-154` | Fresh migration verified. | PASS | `V001` -> `V034` clean migration passes in `PostgresRolesAndFlywayIntegrationTest` & Testcontainers integration suites. |
| `5B-155` | Persistent V032 upgrade verified. | PASS | Live Compose PG backed up (`490,486` bytes) & upgraded `V032 -> V034` (`RUN_1` `00:00.501s`); `CatalogMigrationUpgradeIntegrationTest` passes. |
| `5B-156` | Existing pricing and inventory data preserved. | PASS | Persistent PG retained `tenants=2`, `products=2` and untouched `V032` checksum `-622452309` post-upgrade. |
| `5B-157` | Idempotent application restart verified. | PASS | `RUN_2` startup logged `Schema "public" is up to date.` (`00:00.115s`) & HTTP `200` on `/actuator/health` and `/actuator/health/liveness`. |
| `5B-158` | Spring Modulith and ArchUnit pass. | PASS | `ModuleArchitectureTests` (`2/2`) verifies acyclic 12-module architecture cleanly. |
| `5B-159` | Complete backend regression passes. | PASS | `.\apps\backend\mvnw.cmd -B -ntp clean verify` passed **`398/398` tests across `57` suites** (`0` failures, `0` errors, `0` skipped), `0` Checkstyle violations, `458` Java files Spotless-clean. |
| `5B-160` | Frontend and workspace regression passes. | PASS | `pnpm format:check`, `peers check`, `typecheck`, `lint`, `test` (`19/19` across `6` suites), `build` (`6` packages), and `audit --audit-level=high` (`0` vulns) passed. |
| `5B-161` | OpenAPI and generated SDK synchronized. | PASS | `OpenApiContractSyncTest` (`1/1`) & `pnpm openapi:check` passed with zero drift (`openapi.json`, `index.ts`, `types.gen.ts`). |
| `5B-162` | Applicable security scans verified or honestly pending. | PASS | Remote CI Run `47285325260` passed pinned `gitleaks v8.30.1`, `actionlint v1.7.12`, `trivy v0.76.2` + CycloneDX SBOMs (`5/5` jobs `success`), alongside local `pnpm audit --audit-level=high` (`0` vulns) and Maven SBOM (`181` components); local `clamav` remains stopped intentionally for 3.5 GiB VM budget. |
| `5B-163` | Documentation and sign-off updated. | PASS | Updated `.ai/{CURRENT_STATE,DATABASE_DESIGN,SYSTEM_ARCHITECTURE,SECURITY_ARCHITECTURE,DEVELOPMENT_ROADMAP,PHASE_5B_SIGNOFF}.md` (all 165 individual rows `5B-01`..`5B-165` recorded). |
| `5B-164` | Phase 5C and subsequent scope boundaries preserved. | PASS | Zero `carts`, `cart_items`, `checkout_quotes`, `orders`, `payments`, or Phase `5C+` endpoints/tables created. |
| `5B-165` | No critical unverified requirement represented as passed. | PASS | Pending remote CI checks, disabled GitHub `main` branch protection (`protected: false`), `5D`/`6C` deferred hooks, and statutory CA/legal review (`R-05`) explicitly separated and never claimed passed. |

---

## 4. Deferred Cross-Phase Dependency Register

| Target Phase | Deferred Deliverable / Hook | Owner Module(s) | Phase 5B Prepared Compatibility / Boundary |
|---|---|---|---|
| **Phase `5C`** (Carts & Guest Tokens) | Cart line pricing & single-coupon preview integration using `CouponEvaluator` + persisted cart `applied_coupon_code`; guest token -> registered customer cart merge re-evaluating coupon eligibility on customer identity change. | `checkout`, `customers` | `CouponEvaluator` is purely read-only (`REPEATABLE READ`), guest-safe when unverified cap is absent, and enforces `BR-PROMO-01` single code selection without consuming capacity. |
| **Phase `5D`** (Shipping Zones & Checkout Quotes) | Shipping-zone fee engine & actual execution of `CouponDiscountType.FREE_SHIPPING` inside authoritative quote calculation (`checkout_quotes` 10-min server-locked quote hash). | `checkout` | Schema CHECK & enum already persist `FREE_SHIPPING` metadata cleanly; `CouponInputPolicy` and `PromotionEvaluationPolicy` fail closed until Phase `5D` shipping lines exist. |
| **Phase `6A`** (Orders & Atomic Checkout TX) | Add composite FK `coupon_redemptions (tenant_id, order_id) REFERENCES orders (tenant_id, id)`; orchestrate quote re-verify + inventory reservation + coupon reservation (`operationKey`) in one outer transaction following Section 5 lock order. | `checkout`, `orders`, `inventory` | `V034` created nullable `order_id` + partial unique `uk_coupon_redemptions_active_order`; combined `InventoryReservationPort` + `CouponReservationPort` outer-TX rollback already proven. |
| **Phase `6B`** (Razorpay & COD Payments) | Bind payment attempt initiation & retry semantics to active `RESERVED` hold / fresh `operationKey` if previous hold expired (`RELEASED`/`EXPIRED`) before retry. | `payments`, `checkout`, `orders` | `CouponReservationPort` idempotent replay/conflict semantics & explicit `release`/`redeem` transitions decouple checkout retries cleanly without counter leaks. |
| **Phase `6C`** (Webhook Inbox & `ADR-011` Late Capture) | Implement `ADR-011` late-capture webhook recovery: recover expired hold under capacity if available, OR record audited overage `REDEEMED` (`overage_flag = true`, `overage_redeemed_count += 1`) exclusively inside trusted `6C` webhook recovery path. | `payments`, `checkout`, `inventory` | `V034` provides `overage_flag` + `overage_redeemed_count` and `CouponCounterReconciliationService` already separates ordinary `redeemed_count` from `overage_redeemed_count`. |
| **Later Phases (`8F+`, `9E`, `10D/10E`, `R-05`)** | Merchant `/discounts` management UI (`9E`), subscription billing/entitlement runtime gate (`10D`/`10E`), `R-05` statutory India GST & DPDP CA/legal review, manual GitHub `main` branch protection. | `apps/merchant-dashboard`, `platformops`, external legal/ops | OpenAPI spec & TypeScript SDK (`@hey-api/openapi-ts`) already exported cleanly; `FailClosedEntitlementChecker` preserved intact. |

---

## 5. Phase 5C Readiness & Cross-Module Global Lock Protocol

- **Phase 5C Entry State:** Verified green locally on `V034` (`398/398` backend tests across `57` suites, `0` deadlocks across `8/8` stress iterations, `40/40` `FORCE RLS` tables, zero pending schema fixes in `V033`/`V034`).
- **Mandatory Cross-Module Lock Order (`Phase 5B` / `6A` Checkout & `6C` Recovery):**
  1. `tenants` (`FOR SHARE` — `JdbcTenantTransactionExecutor` / reservation TX entry)
  2. `pg_advisory_xact_lock(hashtextextended('coupon-op:' || tenant_id || ':' || operation_key, 0))` (coupon operation-key serialization)
  3. `customers` (`FOR SHARE` on coupon reserve / `FOR UPDATE` on DPDP privacy processing)
  4. `coupons` (`FOR UPDATE`)
  5. `coupon_counters` (`GLOBAL` row `FOR UPDATE`, then `CUSTOMER` row `FOR UPDATE`)
  6. `coupon_redemptions` (`FOR UPDATE`)
  7. `stock_reservation_groups` -> `inventory_items` (`ORDER BY id ASC FOR UPDATE`) -> `stock_reservations` -> `stock_locations` (`FOR SHARE`) -> `orders` / `payment_attempts`
  *(Note: When `6A` orchestrates inventory + coupons in one TX, either preserve `coupons` -> `inventory` OR ensure `inventory` locks never cycle back into `coupons`/`customers`; since `inventory` only locks `tenants` -> inventory tables and `checkout` only locks `tenants` -> coupon tables, invoking `CouponReservationPort` before or after `InventoryReservationPort` cannot cycle on common tables as long as both hold `tenants FOR SHARE` first and neither locks `orders` ahead of the other.)*
