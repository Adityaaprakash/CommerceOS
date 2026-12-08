# CommerceOS Phase 6C Intermediate Checkpoint (`6C.1`–`6C.4`)

Status: `PHASE_6C_PARTIALLY_COMPLETE_6C_1_TO_6C_4`
Date: `2026-12-08`
Repository: `Adityaaprakash/CommerceOS` (`main`)

---

## 1. Completed Batches (`6C.1`–`6C.4`)

- **Batch `6C.1` — Secure Webhook Inbox, Raw-Body Verification & Deduplication (`9aefbef`)**:
  - Migration `apps/backend/src/main/resources/db/migration/V040__payment_webhooks_and_secret_rotation.sql` (pure LF): adds webhook secret rotation columns/check constraint on `public.payment_connections`, creates `public.webhook_events` (`uk_webhook_events_dedup`, `FORCE ROW LEVEL SECURITY`, `SELECT/INSERT/UPDATE` only to `app_runtime`), and creates `rls_lookup_owner SECURITY DEFINER` function `public.resolve_payment_connection_by_ref`.
  - Raw-body servlet endpoint `POST /api/v1/webhooks/commerce-payments/{connectionRef}` (`PaymentWebhookController`, `/api/v1/webhooks/**` permitAll in `PaymentsSecurityConfigurer`, bounded payload size, rejects client `X-Tenant-Id`).
  - Constant-time Razorpay HMAC-SHA256 verification across active and rotation grace-window webhook secrets (`PaymentWebhookVerifier`, `PaymentEnvelopeCryptoService`, `MerchantPaymentConnectionService`), AES-GCM payload encryption, deduplication, and payload-conflict tracking (`PaymentWebhookService`, `WebhookEventJdbcRepository`).
- **Batch `6C.2` — Authoritative Capture Processing, Order Confirmation & Commercial Finalization (`d490d93`)**:
  - Migration `apps/backend/src/main/resources/db/migration/V041__payment_transactions_and_refund_obligations.sql` (pure LF): creates `public.payment_transactions` (`uk_payment_transactions_dedup`, partial unique `uk_payment_transactions_single_order_funding`, `FORCE ROW LEVEL SECURITY`, `SELECT/INSERT/UPDATE` only to `app_runtime`) and `public.refunds` (`uk_refunds_tenant_op_key`, `uk_refunds_system_exception_tx`, `FORCE ROW LEVEL SECURITY`, `SELECT/INSERT/UPDATE` only to `app_runtime`).
  - Two-stage capture pipeline (`PaymentCaptureProcessor`, `PaymentTransactionJdbcRepository`, `RefundRecordJdbcRepository`):
    - Stage 1 (`REQUIRES_NEW`) durably commits normalized `PENDING_PROCESSING` capture facts and links `payment_attempts`.
    - Stage 2 atomically arbitrates single-funding (`uk_payment_transactions_single_order_funding`), settles coupon & inventory via `OrderConfirmationService` / `CouponSettlementAdapter` (passing `ActorType.SYSTEM` to `stock_movements`), or durably creates `refunds(REQUESTED)` (`REFUND_REQUIRED` / `DUPLICATE_EXCESS_CAPTURE`).
  - Asynchronous webhook inbox processing (`WebhookProcessingService`) and `PaymentVerificationService` order-confirmation healing for prior `CAPTURED` attempts.
- **Batch `6C.3` — Durable Payment Reconciliation Worker (`cdbaf05`)**:
  - `PaymentReconciliationService` and `WorkerPaymentReconciliationScheduler` (`@Profile("worker") @EnableScheduling`, `commerceos.worker.scheduling-enabled=true`, anti-starvation tenant cursor rotation, overlap guard): sweeps pending `webhook_events`, `PENDING_PROCESSING` `payment_transactions`, and unresolved `payment_attempts` with external gateway calls executed strictly outside DB transactions.
  - Lease-generation fencing (`lease_owner`, `lease_generation`, `lease_until`) on `payment_attempts` and `payment_transactions`, bounded retry backoff, exhaustion auditing, `RESTRICTED` tenant continuity, and Micrometer backlog gauges/counters.
- **Batch `6C.4` — ADR-011 Late-Capture Inventory Recovery & Audited Coupon Overage (`21bca3b`)**:
  - `InventoryReservationService.recoverAndAllocateForLateCapture` restores expired holds at original SKU/component quantities when `AVAILABLE` stock suffices (enforcing `V027` timestamp constraints via `max(originalGroup.expiresAt(), dbNow.plusSeconds(60))`).
  - `CouponReservationService.redeemForLateCapture` applies audited late-capture coupon settlement (`COUPON_LATE_CAPTURE_OVERAGE`, `overage_redeemed_count`) without weakening normal checkout cap enforcement.
  - Unrecoverable stock/component shortfalls or terminal/mismatched order states roll back cleanly and persist irreversible `orders.exception_flag = true` + `REFUND_REQUIRED` + `refunds(REQUESTED)` handoff records, with competing late captures converging to one funded winner + duplicate refund obligation.
- **CI Closure & Contract Sync Fixes (Current Checkpoint)**:
  - Restored strict `INVALID_TRANSITION` rejection in `InventoryReservationService.executeAllocateTransaction` when `allocate(...)` targets an already `ALLOCATED` reservation (preserving Phase 5B `StockReservationConcurrencyAndIsolationIntegrationTest` Scenario 8 while `recoverAndAllocateForLateCapture` retains capture idempotency).
  - Updated `IsolationTestSupport.java`, `PostgresRolesAndFlywayIntegrationTest.java` (`41` migrations, target schema `041`), `CatalogMigrationUpgradeIntegrationTest.java` (incremental upgrade through `V041`), and `PostgresRlsAndContextIsolationIntegrationTest.java` (all `55` tenant tables).
  - Synchronized `packages/api-client/openapi/openapi.json`, `packages/api-client/src/generated/index.ts`, and `packages/api-client/src/generated/types.gen.ts`.

---

## 2. Verification Evidence

### Focused Post-Edit Verification (After `InventoryReservationService` fix)

- Command: `apps\backend\mvnw.cmd -f apps\backend\pom.xml -B -ntp spotless:apply checkstyle:check test "-Dtest=StockReservationConcurrencyAndIsolationIntegrationTest,StockReservationLifecycleAndWorkerIntegrationTest,PaymentCaptureProcessingIntegrationTest,PaymentLateCaptureRecoveryIntegrationTest,ModuleArchitectureTests,OpenApiContractSyncTest"`
  - Spotless: clean (`624` Java, `7` format)
  - Checkstyle: `0` violations
  - `Tests run: 21, Failures: 0, Errors: 0, Skipped: 0`:
    - `StockReservationConcurrencyAndIsolationIntegrationTest`: `5/5`
    - `StockReservationLifecycleAndWorkerIntegrationTest`: `5/5`
    - `ModuleArchitectureTests`: `2/2`
    - `OpenApiContractSyncTest`: `1/1`
    - `PaymentCaptureProcessingIntegrationTest`: `5/5`
    - `PaymentLateCaptureRecoveryIntegrationTest`: `3/3`

### Phase 6C Focused Suite, DB Isolation & Workspace Checks

- Combined Checkout/Order/Payment suite (`Payment*,Order*,CheckoutQuote*,CheckoutOrder*` on `21bca3b` + DB/OpenAPI test updates): `66/66` across `18` test classes (`Failures: 0, Errors: 0, Skipped: 0`).
- Database isolation & Flyway upgrade suite:
  - `CatalogMigrationUpgradeIntegrationTest`: `1/1`
  - `PostgresRlsAndContextIsolationIntegrationTest`: `56/56` (`55` tenant tables verified with `FORCE ROW LEVEL SECURITY`)
  - `ModuleArchitectureTests`: `2/2`
  - `PostgresRolesAndFlywayIntegrationTest`: `7/7` (`41` Flyway migrations, target `041`)
- Workspace contract & TypeScript checks:
  - `pnpm openapi:check` passed
  - `pnpm typecheck` passed (`6` workspace packages)
  - `pnpm format:check` passed

*(Remote GitHub Actions CI run for the pushed checkpoint commit is triggered upon pushing `main` and recorded separately via `gh run view`.)*

---

## 3. Pending Work (Not Started)

- **Batch `6C.5`** — Provider Refund Execution API, Worker & Admin Reconciliation Surfaces (`NOT_STARTED`).
- **Batch `6C.6`** — Full `mvnw clean verify` Regression, Persistent Docker Compose Database Upgrade (`V039 -> V041`), Runtime Role Audit & Final `PHASE_6C_SIGNOFF.md` (`NOT_STARTED`).
- **`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`** — Live Razorpay sandbox/test-mode signature & API verification remains pending external merchant test credentials.
