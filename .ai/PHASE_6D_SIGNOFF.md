# CommerceOS — Phase 6D Engineering Sign-Off

**Phase:** Phase 6D — Cash on Delivery (`COD`) Support (`6D.1`–`6D.4`)
**Date:** 2026-12-09
**Baseline Input Commit:** `3f7f68c` (Phase 6C Engineering Closure; CI `48009887446` `5/5`)
**Implementation Commits:** `ba42606` (`6D.1`), `37210f4` (`6D.2`), `f274702` (`6D.3`) + populated upgrade test & Phase 6 closure docs

---

## 1. Scope Implemented vs. Intentionally Deferred

### Delivered Across `6D.1`–`6D.4`

1. **Batch `6D.1` (`ba42606`) — COD Eligibility, Restrictions, Fees & Atomic Order Confirmation:**
   - Added `CodEligibilityPolicy` (`checkout.domain`) evaluating store flag (`tenant_settings.cod_enabled`), serviceable zone flag (`cod_rules.enabled`), zone minimum/maximum order bounds (`codMinimumPaise` / `codMaximumPaise` against `merchandiseSubtotal + netShipping`, excluding COD fee and taxes), custom/personal add-on restriction (`allowCustomItems`), and catalog product `cod_allowed` flags, returning explicit error codes (`COD_STORE_DISABLED`, `COD_ZONE_DISABLED`, `COD_BELOW_MINIMUM`, `COD_ABOVE_MAXIMUM`, `COD_CUSTOM_ITEMS_NOT_ALLOWED`, `COD_PRODUCT_NOT_ELIGIBLE`).
   - Updated quote/placement validation in `CheckoutShippingCalculationService` and `CheckoutOrderService` to compute COD surcharge + tax, persist `cod_allowed_snapshot`, reject payment-method substitution (`PREPAID <-> COD`) with `409 QUOTE_CHANGED`, place confirmed `COD` orders (`status = 'CONFIRMED'`), allocate reserved stock (`INVENTORY_ALLOCATED`), redeem coupons (`COUPON_REDEEMED`), create zero `payment_attempts`, and atomically seed `cod_collections(status = 'DUE')`.
2. **Batch `6D.2` (`37210f4`) — COD Collection Schema, Ledger & Lifecycle (`V043__cod_collections.sql`):**
   - Added `uk_orders_tenant_id_payment_method` on `orders` and created `public.cod_collections` (`DUE`, `COLLECTED`, `RECONCILED`, `FAILED`, `RETURNED`) with composite `(tenant_id, order_id, payment_method)` FK guaranteeing DB-level `COD`-only linkage, positive `expected_amount_paise` / `collected_amount_paise` / `reconciled_amount_paise` (`<= MAX_SAFE_PAISE`), `currency = 'INR'`, status-invariant CHECK constraints (`chk_cod_collections_state_fields`), timestamp ordering (`chk_cod_collections_timestamps`), `FORCE ROW LEVEL SECURITY` (**`56/56`** tenant-scoped tables), and least-privilege grants (`app_runtime`: `SELECT, INSERT, UPDATE` only; zero `DELETE` / `TRUNCATE` / `BYPASSRLS`).
   - Implemented `CodCollection`, `CodCollectionStatus`, `CodCollectionPort`, `CodCollectionService`, `CodCollectionJdbcRepository`, `CodCollectionCursorCodec`, and `OrderPaymentAccessPort.lockOrderByIdForUpdate`, enforcing lock order `tenants FOR SHARE -> orders FOR UPDATE -> cod_collections FOR UPDATE` plus audited transitions (`payments.cod_due_created`, `payments.cod_collected`, `payments.cod_reconciled`, `payments.cod_failed`, `payments.cod_returned`) and `payments.cod.*.v1` outbox events.
3. **Batch `6D.3` (`f274702`) — Merchant COD Collection APIs, Settlement Reconciliation & Authorization:**
   - Implemented `MerchantCodCollectionController`, `MerchantCodCollectionService`, and `MerchantCodDtos`:
     - `POST /api/v1/merchant/orders/{orderId}/cod-collect` (`ORDER_VIEW` + fresh step-up MFA `<= 10m`; `OWNER`, `FINANCE`, `MANAGER`; atomic `Idempotency-Key` lock + `beginOrReplay` with 7-day DB TTL + `409 IDEMPOTENCY_CONFLICT`; amount == `expectedAmountPaise`; `INR`-only; future skew `<= dbNow + 300s`).
     - `POST /api/v1/merchant/orders/{orderId}/cod-reconcile` (`FINANCE_EXPORT` + mandatory step-up MFA; `OWNER`, `FINANCE`, or `MANAGER` explicitly granted `FINANCE_EXPORT`; rejects plain `MANAGER` `403 FORBIDDEN`; validates `reconciledAmountPaise == collectedAmountPaise` and `remittanceRef` `1..128` chars).
     - `GET /api/v1/merchant/orders/{orderId}/cod-collection`, `GET /api/v1/merchant/cod-collections` (signed keyset pagination `1..100`, default `50`), and extended `GET /api/v1/merchant/payments/orders/{orderId}` (`OrderPaymentSummaryResponse.codCollection`), all `ORDER_VIEW`-scoped and denied to `FULFILMENT` / `CATALOG`.
     - `RESTRICTED` tenant lifecycle permits COD collection/reconciliation on existing confirmed COD orders (`SUSPENDED` / `ARCHIVED` denied).
   - Synced OpenAPI & TypeScript SDK (`packages/api-client`).
4. **Batch `6D.4` — Security Audit, Populated Upgrade Verification, Full Regression & Closure:**
   - Added `PopulatedV042ToV043UpgradeIntegrationTest` (`V042 -> V043` upgrade over multi-tenant populated pre-upgrade state, preserving checksums/history and running live post-upgrade COD checkout -> `CONFIRMED` -> `DUE` -> `COLLECTED` -> `RECONCILED` with cross-tenant isolation).
   - Extended [payment-and-refund-runbook.md](../docs/operations/payment-and-refund-runbook.md) Section 6 with COD operations guidance.

### Intentionally Deferred to Phase 7+

- Carrier shipping booking, tracking sync, Shiprocket webhooks, GST invoice / credit-note PDFs, returns/RTO automated workflows, general manual merchant refunds, notifications, and frontend screens (`Phase 8+`).

---

## 2. Database & Global Lock Order Verification

- **Migrations Applied:** `43/43` (`V001`–`V042` untouched and byte-identical; `V043__cod_collections.sql` checksum `1568031015`, pure LF `SQL_CRLF_COUNT=0`).
- **RLS & Privileges:** **`56/56`** tenant-scoped tables enforcing `ENABLE` + `FORCE ROW LEVEL SECURITY` (`cod_collections`: `relrowsecurity=true`, `relforcerowsecurity=true`); `app_runtime`, `migration_owner`, and `rls_lookup_owner` all `rolsuper=false, rolbypassrls=false`; `app_runtime` holds `INSERT, SELECT, UPDATE` only on `cod_collections` (zero `DELETE` on any ledger/financial table).
- **Lock Order (`CodCollectionService` & `MerchantCodCollectionService`):** `tenants (FOR SHARE)` -> `pg_advisory_xact_lock + idempotency_records (FOR UPDATE)` -> `orders (FOR UPDATE)` -> `cod_collections (FOR UPDATE)` -> `outbox_events` / `audit_logs`.

---

## 3. Verification Evidence (`2026-12-09`, Batch 6D.4)

### Full Integrated Backend Regression (`mvnw -B -ntp clean verify`)

- **Total:** **`548/548` tests passed across `93` Surefire suites** (`0` failures, `0` errors, `0` skipped).
- **Quality & Packaging:** Spotless clean (`648` Java files + `7` format files), Checkstyle **`0` violations**, `ModuleArchitectureTests` (`2/2`), `OpenApiContractSyncTest` (`1/1`), `PostgresRolesAndFlywayIntegrationTest` (`7/7`), `PostgresRlsAndContextIsolationIntegrationTest` (`57/57` — `56/56` tenant tables audited), CycloneDX BOM (`181` components in `apps/backend/target/bom.json`), boot JAR packaged (`apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar`, `97,336,012` bytes).
- **Key Phase 6D Suites Verified in `clean verify`:**
  - `CodEligibilityPolicyUnitTests`: `1/1`
  - `CheckoutCodEligibilityAndPlacementIntegrationTest`: `5/5`
  - `CodCollectionLifecycleUnitTests`: `3/3`
  - `CodCollectionLifecycleAndConcurrencyIntegrationTest`: `4/4`
  - `MerchantCodCollectionApiAndSecurityIntegrationTest`: `4/4`
  - `PopulatedV042ToV043UpgradeIntegrationTest`: `1/1`
  - `RbacPermissionMatrixUnitTests`: `107/107`

### Persistent Compose PostgreSQL Upgrade (`V042 -> V043`)

- **Pre-Upgrade Backup (`V042`):** Logical SQL dump saved outside Git at `%LOCALAPPDATA%\Temp\commerceos-v042-backup.sql` (`369,540` bytes); pre-upgrade baseline verified `V042` (`55` `FORCE RLS` tables, `tenants=2, products=2, orders=0`).
- **`RUN_1` (Upgrade Execution):** Packaged JAR (`--spring.profiles.active=local`) validated `43` migrations, applied `043 - cod collections` in `00:00.310s`, started in `28.269s`; `/actuator/health` returned HTTP `200` `{"groups":["liveness","readiness"],"status":"UP"}`.
- **`RUN_2` (Idempotent Restart):** Confirmed `Schema "public" is up to date. No migration necessary.`, started in `27.126s`; `/actuator/health` returned `{"groups":["liveness","readiness"],"status":"UP"}`; `V038`–`V042` checksums preserved identically and `V043` recorded checksum `1568031015`.

### Workspace & Supply-Chain Verification

- `pnpm openapi:check`: passed (`OpenApiContractSyncTest` `1/1`, zero drift)
- `pnpm format:check`: passed
- `pnpm -r peers check`: passed
- `pnpm typecheck`: passed across all `6` workspace packages
- `pnpm lint`: passed
- `pnpm test`: **`19/19`** Vitest tests passed (`packages/api-client` `7`, `packages/validation` `7`, `packages/ui` `1`, `apps/platform-admin` `1`, `apps/storefront` `1`, `apps/merchant-dashboard` `2`)
- `pnpm build`: passed across all `6` workspace packages
- `pnpm audit --audit-level=high`: exited `0` (`1 low` transitive advisory, zero critical/high/moderate)
- `git diff --check`: passed (`SQL_CRLF_COUNT=0`)
