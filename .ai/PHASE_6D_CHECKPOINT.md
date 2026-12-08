# CommerceOS Phase 6D Intermediate Checkpoint (`6D.1`–`6D.2`)

Status: `PHASE_6D_PARTIALLY_COMPLETE_6D_1_TO_6D_2`
Date: `2026-12-08`
Repository: `Adityaaprakash/CommerceOS` (`main`)
Baseline Commit: `3f7f68c49b57086d684eeb7c344eb83052bb9b07` (`Phase 6C Complete`, CI Run `48020735700` `5/5` Passed)
Phase 6D.1 Commit: `ba426060e3ee4e1e59a8dc036d81d443847a7793` (`feat(checkout): implement atomic COD placement and authoritative eligibility`)
Phase 6D.2 Commit: `37210f4` (`feat(payments): establish tenant-scoped COD collection ledger and lifecycle`)

---

## 1. Completed Batches (`6D.1`–`6D.2`)

- **Batch `6D.1` — COD Eligibility, Restrictions, Fees & Atomic Order Confirmation (`ba42606`)**:
  - Database schema migration `apps/backend/src/main/resources/db/migration/V043__cod_collections.sql` (pure LF; committed `V001`–`V042` untouched):
    - Adds `uk_orders_tenant_id_payment_method UNIQUE (tenant_id, id, payment_method)` on `public.orders`.
    - Creates `public.cod_collections` with `payment_method varchar(16) NOT NULL DEFAULT 'COD' CHECK (payment_method = 'COD')`, `uk_cod_collections_tenant_id`, `uk_cod_collections_tenant_order`, composite FK `(tenant_id, order_id, payment_method) REFERENCES public.orders(tenant_id, id, payment_method) ON DELETE RESTRICT`, timestamp constraint `chk_cod_collections_timestamps`, strict 5-state field invariant constraint `chk_cod_collections_state_fields`, partial reconciliation index `idx_cod_collections_due_reconcile`, tenant status index `idx_cod_collections_tenant_status`, `ENABLE`/`FORCE ROW LEVEL SECURITY`, `REVOKE ALL FROM PUBLIC`, and `GRANT SELECT, INSERT, UPDATE TO app_runtime` (zero `DELETE`).
  - Centralized COD eligibility & payment-method substitution protection:
    - `CodEligibilityPolicy` (`checkout/domain`): validates tenant `cod_enabled`, zone postal & COD availability rules, COD ceiling, item/product `cod_allowed` eligibility, and itemized reason codes (`TENANT_COD_DISABLED`, `PRODUCT_NOT_COD_ELIGIBLE`, `POSTAL_COD_UNAVAILABLE`, `ORDER_TOTAL_EXCEEDS_COD_LIMIT`).
    - `CheckoutShippingCalculationService` & `CheckoutQuoteDeltaPolicy`: exposes `codTaxRuleId` / `codTaxRuleVersion` on `policySnapshot`, enforces server-side payment-method substitution detection (`409 QUOTE_CHANGED`).
    - `CheckoutOrderDtos`, `CheckoutOrderService`, and `checkout/package-info.java` (authorizing `payments :: application` & `payments :: domain`): persists `paymentMethod`, `codFeePaise`, and `codCollectionStatus` in `OrderPlacementResponse`; includes `paymentMethod` in idempotency `requestHash`; routes COD checkout through `placeCodOrder` (`reserveCoupon -> reserveStock -> allocate -> redeem -> OrderConfirmationService.confirmCodOrder -> CodCollectionPort.createDueCollection`), leaving `PaymentInitiationService` strictly limited to `PREPAID` `PENDING_PAYMENT` orders.
    - Synchronized `packages/api-client/openapi/openapi.json` & `packages/api-client/src/generated/types.gen.ts`.
- **Batch `6D.2` — COD Collection Persistence, Financial Ledger & Lifecycle (`37210f4`)**:
  - Domain & Persistence (`payments`):
    - `CodCollectionStatus` (`DUE -> {COLLECTED, FAILED, RETURNED}`, `COLLECTED -> {RECONCILED, RETURNED}`, terminal `RECONCILED | FAILED | RETURNED`), `CodCollectionSource` (`COURIER | MERCHANT | MANUAL_DELIVERY | SHIPROCKET_WEBHOOK`), immutable `CodCollection` record enforcing safe INR paise bounds and state/evidence/timestamp invariants, and `CodCollectionJdbcRepository` (`insertDueIfAbsent`, `findById`, `findByOrderId`, `lockByIdForUpdate`, `lockByOrderIdForUpdate`, `updateLifecycleState`, `listByTenant`, `dbClockNow`).
  - Orders boundary support (`orders`):
    - Added `OrderPaymentAccessPort.lockOrderByIdForUpdate(UUID tenantId, UUID orderId)` and `OrderPaymentAccessService.lockOrderByIdForUpdate(...)` delegating to `OrderJdbcRepository.lockByIdForUpdate(...)` (preserving Modulith DAG where `orders` does not depend on `payments`).
  - Application Service (`payments`):
    - `CodCollectionPort` & `CodCollectionService` now export `createDueCollection`, `recordCollected`, `reconcile`, `markFailed`, `markReturned`, `findByOrderId`, `findDetailByOrderId`, `findDetailById`, and bounded keyset `listByTenant(limit 1..100)`.
    - Acquires locks strictly in `tenants FOR SHARE -> orders FOR UPDATE -> cod_collections FOR UPDATE` order, verifies `OrderPaymentMethod.COD` and eligible `OrderStatus`, enforces idempotent replay vs `409 IDEMPOTENCY_CONFLICT` vs `409 INVALID_TRANSITION`, performs optimistic `version` CAS, sanitizes metadata via `SafeMetadataSanitizer.sanitizeSummary`, and records tenant audit & outbox events (`payments.cod.due.v1`, `payments.cod.collected.v1`, `payments.cod.reconciled.v1`, `payments.cod.failed.v1`, `payments.cod.returned.v1`) once per logical transition.
  - Database & Security Verification Suites Updated:
    - Updated `PostgresRolesAndFlywayIntegrationTest` (`43` migrations, target `"043"`, `[42]` = `V043__cod_collections.sql`), `CatalogMigrationUpgradeIntegrationTest` (`verifyPhase6DUpgradeV043`), and `PostgresRlsAndContextIsolationIntegrationTest` (`56/56` tenant-scoped tables enforcing `FORCE ROW LEVEL SECURITY` including `cod_collections`).

---

## 2. Verification Evidence (`37210f4`)

- **Backend Code Formatting, Style & Architecture:**
  - `Spotless`: `643` Java files & `7` format files clean.
  - `Checkstyle`: `0` violations across `src/main` & `src/test`.
  - `SQL_CRLF_COUNT=0`; `git diff --check` passed.
  - `ModuleArchitectureTests`: `2/2` passed.
- **Focused Batch A Suite (`29/29` passed, `Failures: 0, Errors: 0, Skipped: 0`):**
  - `CodEligibilityPolicyUnitTests`: `1/1`
  - `CodCollectionLifecycleUnitTests`: `3/3`
  - `CheckoutCodEligibilityAndPlacementIntegrationTest`: `5/5`
  - `CheckoutAtomicOrderOrchestrationIntegrationTest`: `6/6`
  - `CodCollectionLifecycleAndConcurrencyIntegrationTest`: `4/4` (covers full lifecycle, audit/outbox single-emission idempotency, payment-method & order-status guards, `CountDownLatch` concurrent `collect` vs `failed` & duplicate `collect` & conflicting `reconcile` races, `app_runtime` RLS cross-tenant isolation, `DELETE` denial, unbound-session fail-closed behavior, and assertion that Batch `6D.3` HTTP endpoints `/cod-collect` & `/cod-reconcile` are not yet mapped)
  - `ModuleArchitectureTests`: `2/2`
  - `PostgresRolesAndFlywayIntegrationTest`: `7/7` (`43` migrations, target `043`)
  - `CatalogMigrationUpgradeIntegrationTest`: `1/1`
- **Focused Batch B Suite (`68/68` passed, `Failures: 0, Errors: 0, Skipped: 0`):**
  - `PostgresRlsAndContextIsolationIntegrationTest`: `57/57` (all `56/56` tenant-scoped tables including `cod_collections` verified for `FORCE RLS`, cross-tenant FK denial, zero `DELETE`, and fail-closed isolation)
  - `PaymentCaptureProcessingIntegrationTest`: `5/5`
  - `PaymentRefundExecutionAndConcurrencyIntegrationTest`: `6/6`
- **Contracts & Workspace Verification:**
  - `pnpm openapi:check` (`OpenApiContractSyncTest` `1/1` + generated TypeScript types match) passed.
  - `pnpm typecheck` (`6` workspace projects) passed.
  - `pnpm format:check` passed.

*(Remote GitHub Actions CI run for pushed `main` commits `ba42606` + `37210f4` + this checkpoint is recorded immediately upon push completion.)*

---

## 3. Pending Work (Not Started)

- **Batch `6D.3`** — Merchant COD Collection & Reconciliation REST APIs, step-up MFA / permission enforcement, OpenAPI & TypeScript client regeneration (`NOT_STARTED`).
- **Batch `6D.4`** — Final Phase 6D Audit, Full `mvnw clean verify` Regression, Persistent Local Compose DB Upgrade (`V042 -> V043`), Populated Runtime Verification & Final `PHASE_6D_SIGNOFF.md` (`NOT_STARTED`).
- **Phases `7A–7E` & Frontend** — Fulfilment, Shiprocket webhook COD bridge, general refunds, notifications & UI (`NOT_STARTED`).
- **`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`** — Live Razorpay sandbox/test-mode signature & API verification remains pending external merchant test credentials.

---

## 10. Batch `6D.3` Implementation Handoff

1. **Persistence & Schema Ready (`V043`):**
   - `public.cod_collections` is live and enforced with `FORCE ROW LEVEL SECURITY` (`56/56`), composite FK `(tenant_id, order_id, payment_method)` to `public.orders`, and no `DELETE` grants for `app_runtime`. Do **NOT** modify `V001`–`V043`.
2. **Existing Domain & Application Services (`payments` module):**
   - **Port:** `com.commerceos.payments.application.CodCollectionPort` (`CodCollectionService` bean) already provides:
     - `recordCollected(RecordCodCollectedCommand)`
     - `reconcile(ReconcileCodCollectionCommand)`
     - `markFailed(FailCodCollectionCommand)`
     - `markReturned(ReturnCodCollectionCommand)`
     - `findDetailByOrderId(UUID tenantId, UUID orderId)`
     - `findDetailById(UUID tenantId, UUID collectionId)`
     - `listByTenant(UUID tenantId, CodCollectionStatus status, Instant cursorCreatedAt, UUID cursorId, int limit)`
   - **Repository & Orders Bridge:** `CodCollectionJdbcRepository` + `OrderPaymentAccessPort.lockOrderByIdForUpdate` already maintain lock order `tenants FOR SHARE -> orders FOR UPDATE -> cod_collections FOR UPDATE`.
3. **Endpoints to Build in `6D.3`:**
   - Merchant COD operational endpoints under `/api/v1/merchant/orders/{orderId}/cod-collect`, `/api/v1/merchant/orders/{orderId}/cod-reconcile`, and tenant-scoped COD read/list surfaces (verify exact path/DTO specs in `.ai/API_STANDARDS.md` & `.ai/FEATURE_SPECIFICATION.md`).
   - Enrich existing `MerchantOrderController` / payment-summary read projections if `codCollection` detail fields are surfaced in `6D.3`.
4. **RBAC & Security Requirements for `6D.3` Endpoints:**
   - Guard through `MerchantAuthorizationGuard` with tenant-scoped `ORDER_VIEW` (`OWNER`, `MANAGER`, `FINANCE`) — verify exact role breakdown (`OWNER`/`MANAGER`/`FINANCE` vs `FINANCE`-specific or `OWNER` step-up MFA on sensitive manual financial mutations per `.ai/SECURITY_ARCHITECTURE.md` & `PermissionPolicy`). Ensure `CATALOG`, `FULFILMENT`, unauthenticated/anonymous, shopper, and cross-tenant actors receive `403`/`404` fail-closed responses.
   - Support HTTP `Idempotency-Key` / `If-Match` concurrency expectations consistent with `MerchantPaymentIntegrationController` / `CodCollectionService` optimistic versions, then run `pnpm openapi:generate` and `pnpm openapi:check` before committing `6D.3`.
