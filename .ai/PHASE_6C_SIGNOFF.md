# CommerceOS — Phase 6C Sign-Off (`6C.1` – `6C.6`)

**Status:** **PHASE 6C ENGINEERING COMPLETE — LOCAL & REMOTE GATES TARGETED (`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`)**
**Date:** `2026-12-08`
**Previous Checkpoint:** `e383014c2c585d96ce806f4963e960d6e4a18657` (`6C.1`–`6C.4`, CI Run `47999025247` `5/5` Passed)
**Phase 6C.5 Implementation Commit (`main`):** `e4a551b`
**Operational Runbook:** [payment-and-refund-runbook.md](../docs/operations/payment-and-refund-runbook.md)
**Intermediate Checkpoint Preserved:** [PHASE_6C_CHECKPOINT.md](./PHASE_6C_CHECKPOINT.md)

---

## 1. Completed Scope (`6C.1` – `6C.6`)

1. **`6C.1` — Durable Webhook Inbox & Secret Rotation (`V040`):**
   - `PaymentWebhookController` (`POST /api/v1/webhooks/commerce-payments/{connectionRef}`), bounded 256 KiB raw-body ingestion rejecting client `X-Tenant-Id` headers.
   - `V040` `rls_lookup_owner SECURITY DEFINER` `resolve_payment_connection_by_ref` pre-tenant resolution, constant-time `PaymentWebhookVerifier` HMAC-SHA256 verification before JSON parsing, strict `account_id == external_account_id` enforcement, `24h` previous-webhook-secret rotation grace window, and `webhook_events` deduplication (`409` conflict flagging).
2. **`6C.2` — Two-Stage Atomic Capture Settlement:**
   - `PaymentCaptureProcessor` (Stage-1 `REQUIRES_NEW` durable `payment_transactions(PENDING_PROCESSING)` + Stage-2 atomic `OrderConfirmationService` & `CouponSettlementAdapter`), partial unique `uk_payment_transactions_single_order_funding`, `DUPLICATE_EXCESS_CAPTURE` arbitration routing excess captures to `refunds(REQUESTED)`, and automatic healing of Phase 6B `CAPTURED` unprocessed attempts.
3. **`6C.3` — Durable Payment Reconciliation Worker:**
   - `PaymentReconciliationService` & `WorkerPaymentReconciliationScheduler` (`@Profile("worker")`), anti-starvation tenant ordering, `FOR UPDATE SKIP LOCKED` + `lease_generation` fencing, external gateway lookups outside DB transactions, retry backoff, and Micrometer backlog gauges/counters.
4. **`6C.4` — `ADR-011` Late-Capture Recovery & Audited Coupon Overage:**
   - `InventoryReservationService.recoverAndAllocateForLateCapture` (sorted `inventory_id` row locking for base & component SKUs), `CouponReservationService.redeemForLateCapture` (`overage_redeemed_count` + `COUPON_LATE_CAPTURE_OVERAGE`), and unrecoverable stock rollback persisting `orders.exception_flag = true`, `REFUND_REQUIRED`, and `refunds(REQUESTED)`.
5. **`6C.5` — Automatic Exception Refunds, Guardrails & Minimal Merchant Visibility (`V042`):**
   - `V042` extends `public.refunds` (`mode`, `expected_external_account_id`, `provider_receipt`, `execution_stage`, `outcome_uncertainty`, `provider_refund_status`, `exception_required`, lease & uniqueness constraints) keeping tenant `FORCE RLS` table count at `55`.
   - `RefundCommitmentService` cumulative balance guard (`REQUESTED + SUBMITTED + SUCCEEDED + uncertain FAILED <= tx.amount_paise` under `payment_transactions FOR UPDATE`).
   - `RazorpayPaymentProviderAdapter` (`POST /v1/payments/{id}/refund` with `speed="normal"`, `receipt <= 40` chars, `Redirect.NEVER`, no blind POST retries; `GET /v1/refunds/{id}`; `GET /v1/payments/{id}/refunds`) & `RazorpayHttpAdapterWireContractUnitTests` (`2/2`).
   - `RefundOutcomeProcessor` + `RefundExecutionService` two-phase leased execution, `LOCAL_PERSIST_FAILED` conservative recovery, webhook events `refund.created`/`processed`/`failed`/`speed_changed`, and `ORDER_VIEW`-guarded read endpoints `GET /api/v1/merchant/payments/orders/{orderId}` & `GET /api/v1/merchant/refunds`.
6. **`6C.6` — Audit, Regression, Migration & Engineering Closure:**
   - Complete financial security audit, operational runbook (`docs/operations/payment-and-refund-runbook.md`), full `clean verify` regression, CycloneDX SBOM (`181` components), persistent Compose `V039 -> V042` upgrade, isolated populated `V039 -> V042` upgrade + runtime scenario verification, and full workspace quality gates.

---

## 2. Database Schema & Privilege Verification (`V001` – `V042`)

- **Flyway Applied Migrations:** `42 / 42` (`SQL_CRLF_COUNT=0`; committed `V001`–`V041` unmodified; `V042` checksum `1659034527`, `V041` checksum `861647279`, `V040` checksum `-431442371`, `V039` checksum `-846141942`).
- **`FORCE ROW LEVEL SECURITY`:** Verified across all `55 / 55` tenant-scoped tables in `public`, including `payment_connections`, `payment_attempts`, `webhook_events`, `payment_transactions`, and `refunds`.
- **Role & Privilege Separation (`commerceos-postgres` post-upgrade):**
  - `app_runtime`: `rolsuper=false`, `rolbypassrls=false`, `rolcreaterole=false`, `rolcreatedb=false`.
  - Table grants on `payment_connections`, `payment_attempts`, `webhook_events`, `payment_transactions`, and `refunds`: strictly `INSERT, SELECT, UPDATE` (zero `DELETE` / `TRUNCATE` / `TRIGGER`).

---

## 3. Verification Evidence (`e4a551b` Final Codebase)

### 3.1 Full Backend Maven Build & Testcontainers Suite
Command: `apps\backend\mvnw.cmd -f apps\backend\pom.xml -B -ntp clean verify`
- **Surefire Result:** **`Tests run: 529, Failures: 0, Errors: 0, Skipped: 0`** across **`87` suites**.
- **Code Style & Architecture:** Spotless clean (`632` Java + `7` format files), Checkstyle `0` violations, `ModuleArchitectureTests` (`2/2`), `OpenApiContractSyncTest` (`1/1`).
- **Database & Security Suites:** `PostgresRolesAndFlywayIntegrationTest` (`7/7`, target `"042"`), `CatalogMigrationUpgradeIntegrationTest` (`1/1`), `PostgresRlsAndContextIsolationIntegrationTest` (`56/56`, `55/55` `FORCE RLS` tables).
- **Payment & Concurrency Suites:** `PaymentDomainAndCryptoUnitTests` (`2/2`), `RazorpayHttpAdapterWireContractUnitTests` (`2/2`), `PaymentSchemaAndConnectionIntegrationTest` (`2/2`), `PaymentInitiationAndReconciliationIntegrationTest` (`3/3`), `PaymentApiAndCallbackSecurityIntegrationTest` (`4/4`), `PaymentWebhookInboxIntegrationTest` (`3/3`), `PaymentCaptureProcessingIntegrationTest` (`5/5`), `PaymentReconciliationWorkerIntegrationTest` (`3/3`), `PaymentLateCaptureRecoveryIntegrationTest` (`3/3`), `PaymentRefundExecutionAndConcurrencyIntegrationTest` (`6/6`).
- **Supply Chain & Packaging:** CycloneDX SBOM generated at `apps/backend/target/bom.json` (`181` components); boot JAR packaged at `apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar` (`97,262,036` bytes).

### 3.2 Persistent Compose PostgreSQL Upgrade (`V039 -> V042`)
- **Pre-Upgrade Backup:** `commerceos-v039-backup.sql` (`307,187` bytes, stored in scratch outside Git).
- **`RUN_1` (Upgrade `039 -> 042` via packaged JAR `--spring.profiles.active=local`):** Applied `V040`, `V041`, `V042` in `00:00.544s`; `Started CommerceOsApplication in 17.574 seconds`; `GET /actuator/health` -> `200` `{"groups":["liveness","readiness"],"status":"UP"}`.
- **`RUN_2` (Idempotent Restart):** `Current version of schema "public": 042`, `Schema "public" is up to date. No migration necessary.`; `Started CommerceOsApplication in 15.764 seconds`; `GET /actuator/health` -> `200 UP`.
- **Preserved State & Checksums:** `42/42` Flyway rows (`V032` `-622452309`, `V033` `1760958017`, `V034` `1192614715`, `V035` `1717696770`, `V036` `1309320696`, `V037` `1292491589`, `V038` `-266498082`, `V039` `-846141942`, `V040` `-431442371`, `V041` `861647279`, `V042` `1659034527`), `55` `FORCE RLS` tables, `tenants=2, products=2, orders=0`.

### 3.3 Isolated Populated `V039 -> V042` Upgrade & Runtime Verification
Executed against an isolated disposable `postgres:16.15-alpine` container bootstrapped with `01-init-roles.sh`, migrated strictly to `target=039`, populated across two tenants (`pop-alpha`, `pop-beta`), upgraded cleanly via the packaged boot JAR to `V042`, and exercised with signed webhook ingestion, worker reconciliation, and a local mock Razorpay HTTP server:
- **Exact Row & Amount Preservation Across `V039 -> V042`:** `tenants=2, products=4, variants=4, inv=4, res=7, mov=4, coupons=1, cc=1, cred=2, cust=2, carts=1, quotes=1, orders=6, sum_order_paise=460000, items=6, addons=1, hist=6, pconn=2, patt=6, sum_att_paise=460000` (`flyway=39 -> 42`).
- **Post-Upgrade Runtime Settlement (`SCENARIOS_SETTLED=true`, `WEBHOOKS_POSTED=4`):**
  - `ORD-2026-00001` (`CAPTURED` unprocessed pre-upgrade attempt): `orders.status = CONFIRMED`, `payment_transactions.commercial_status = CONFIRMED_ORDER`.
  - `ORD-2026-00002` (`AUTHORIZED` + webhook `payment.captured`): `orders.status = CONFIRMED`, `payment_transactions.commercial_status = CONFIRMED_ORDER`.
  - `ORD-2026-00003` (`EXPIRED` recoverable late capture): `orders.status = CONFIRMED`, `payment_transactions.commercial_status = LATE_CAPTURE_RECOVERED`.
  - `ORD-2026-00004` (`EXPIRED` unrecoverable late capture): `orders.status = EXPIRED`, `payment_transactions.commercial_status = REFUND_REQUIRED`, automatic exception refund executed via mock `POST /v1/payments/pay_pop_4/refund` (`amount=160000, speed="normal", receipt="rf_..."`) -> `refunds(SUCCEEDED / COMPLETED / rfnd_pop_4)`.
  - `ORD-2026-00005` (`INITIATING` stale lease): reconciled to `FAILED`.
  - Coupon counters finalized (`reserved=0, redeemed=2, overage=0`), inventory allocated (`20` base `reserved=1, allocated=4`; `15` component `reserved=0, allocated=2`; `1` limited `reserved=0, allocated=0`), and cross-tenant `app_runtime` RLS under Tenant B returned `0` rows across `orders`, `payment_transactions`, `refunds`, and `webhook_events`.

### 3.4 Workspace Quality & Security Gates
- `pnpm openapi:check` passed (`OpenApiContractSyncTest` + generated OpenAPI contract/types match backend).
- `pnpm format:check` passed (`prettier --check .`).
- `pnpm -r peers check` passed (`No peer dependency issues found`).
- `pnpm typecheck` passed across `6` workspace packages.
- `pnpm lint` passed (`eslint .`).
- `pnpm test` passed across `6` workspace packages (`19 / 19`: `packages/api-client` `7/7`, `packages/validation` `7/7`, `packages/ui` `1/1`, `apps/platform-admin` `1/1`, `apps/storefront` `1/1`, `apps/merchant-dashboard` `2/2`).
- `pnpm build` passed across `6` workspace packages (`next build` + Vite + `tsc --noEmit`).
- `pnpm audit --audit-level=high` passed (`0` critical/high/moderate; `1` low advisory).
- `git diff --check` passed.

---

## 4. Explicit External Verification Gate & Phase 6D Readiness

| Surface | Verification Tier | Current Status |
|---|---|---|
| Razorpay Adapter Wire Contract (`/v1/orders`, `/v1/payments`, `/v1/payments/{id}/refund`, `/v1/refunds/{id}`, `/v1/payments/{id}/refunds`) | `RazorpayHttpAdapterWireContractUnitTests` + Local HTTP Stub | **Verified (`2/2` + live JAR HTTP stub)** |
| Live / Sandbox Razorpay API (`api.razorpay.com`) | Real Razorpay TEST account credentials & signed webhook delivery | **`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`** (`.env` contains zero Razorpay credentials) |
| General Merchant Refund Initiation / Manual Payout Workflows | Deferred per roadmap | **Out of Phase 6C scope (Phase 7C)** |

**Next Recommended Engineering Phase:** `Phase 6D — COD Order Confirmation, Fraud/Limit Enforcement & Transition Rules` (plus `REAL_RAZORPAY_TEST_VERIFICATION_PENDING` execution once Razorpay TEST keys are provisioned).
