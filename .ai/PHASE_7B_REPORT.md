# CommerceOS — Phase 7B: Shiprocket Integration & Shipping Lifecycle Report

Date: 2026-12-09 | Authoritative Baseline: Phase 7B Complete (`7B.1`–`7B.5` Implemented & Verified Locally; Pending Final Closure CI) | Branch: `main`

---

## 1. Executive Summary

Phase 7B delivers **Shiprocket Integration & Shipping Lifecycle** inside the existing provider-neutral `fulfilment` module while preserving Phase 7A manual fulfilment, inventory deduction-at-dispatch guarantees, ADR-009 dispatch invoicing, and COD financial independence:

1. **7B.1 — Shipping Infrastructure & Merchant Connections (`V045`):** Tenant-scoped merchant Shiprocket account connections (`shipping_connections`), AES-256-GCM envelope encryption via `MasterKeyProvider` / `PaymentEnvelopeCryptoService` with AAD bound to `(tenant_id, connection_id, credential_version, mode)`, secret/credential rotation (`X-Expected-Credential-Version`), connection health checks, disablement, and pre-tenant lookup (`resolve_shipping_connection_by_ref`).
2. **7B.2 — Shiprocket Adapter & Shipment Orchestration (`V046`):** Focused components (`ShiprocketTokenService`, `ShiprocketPayloadCodec`, `ShiprocketShippingProviderAdapter`, `ShippingParcelCalculator`, `ShippingProviderOperationJdbcRepository`, `ShiprocketShipmentOrchestrationService`, `MerchantShiprocketController`) executing a two-transaction leased remote-I/O architecture (`INITIATING` lease → remote Shiprocket API outside any DB transaction → short finalize transaction).
3. **7B.3 — Webhook Verification & Reconciliation (`V047`):** Pre-tenant `POST /api/v1/webhooks/shipping/{connectionRef}` authenticated via constant-time `x-api-key` verification with 24-hour previous-secret rotation grace, `413` bounded payload guard, `X-Tenant-Id` header rejection, durable `shipping_webhook_events` deduplication and conflict detection, monotonic tracking normalization (`ShiprocketStatusPolicy`, `ShippingTrackingStateApplier`), critical delivery confirmation via Shiprocket API (`DELIVERED` / `RTO_DELIVERED`), and scheduled worker reconciliation (`ShippingReconciliationService`, `WorkerShippingReconciliationScheduler` under `@Profile("worker")`).
4. **7B.4 — Delivery Exceptions, RTO & Manual Fallback:** Provider exception / RTO / manual-fallback endpoints (`MerchantShipmentLifecycleController`, `ShipmentLifecycleExceptionService`), outage manual-fallback with ambiguity blocking, Shiprocket endpoint blocking once manual fallback is active, tracking history endpoint, strict `PENDING -> EXPLICIT Phase 7C` RTO boundary (zero blind restock, zero automatic refund creation, zero automatic COD ledger mutations).
5. **7B.5 — Verification, Persistent Migration & Closure:** Added Golden Scenarios **C** & **I** integration test coverage in `ShiprocketOrchestrationIntegrationTest`, passed full `584/584` backend regression across `101` Surefire suites, verified all workspace/OpenAPI/audit gates, and upgraded the persistent Compose PostgreSQL instance cleanly from `V043` to `V047` with external backup and idempotent restart checks.

---

## 2. Checkpoint History

| Sub-phase | Commit | Description | CI Run | Result |
|---|---|---|---|---|
| **7B.1** | `1d1024b` | Shipping infrastructure and merchant connections (`V045`) | `48263305213` | `5/5` jobs passed (with `0c16b2d`) |
| **7B.1 fix** | `0c16b2d` | Update populated upgrade test expectations for `V045` | `48263305213` | `5/5` jobs passed |
| **7B.2** | `0c42268` | Shiprocket adapter and shipment orchestration (`V046`) | `48272310420` | `5/5` jobs passed |
| **7B.3** | `4fb1431` | Webhook verification, tracking normalization, reconciliation (`V047`) | `48278538593` | `5/5` jobs passed |
| **7B.4** | `54fe519` | Delivery exceptions, RTO handling, manual fallback | `48282762109` | `5/5` jobs passed |
| **7B.5** | Closure checkpoint | Golden C & I test + final regression + `V043->V047` DB upgrade + sign-off | Pending final push | Local verification complete |

---

## 3. Delivered Scope

### 3.1 Database Schema & Migrations (`V045`–`V047`)

- **`V045__shipping_connections.sql`** (`checksum=326444898`):
  - `public.shipping_connections` with tenant-scoped keys, `connection_ref`, `mode` (`TEST`/`LIVE`), envelope-encrypted credentials & webhook secret, `credential_version`, validation status, `ENABLE` + `FORCE ROW LEVEL SECURITY`, and least-privilege `app_runtime` permissions (no `DELETE`/`TRUNCATE`).
  - `resolve_shipping_connection_by_ref` `SECURITY DEFINER` function for pre-tenant webhook authentication without `BYPASSRLS` on `app_runtime`.
- **`V046__shiprocket_operations_and_shipment_metadata.sql`** (`checksum=1539351135`):
  - Extended `public.shipments` with provider metadata, lease/operation columns, and indexes.
  - Added `public.shipping_provider_operations` with `ENABLE` + `FORCE ROW LEVEL SECURITY` and least-privilege `app_runtime` permissions.
- **`V047__shipping_webhook_events_and_tracking.sql`** (`checksum=847947452`):
  - Added `public.shipping_webhook_events` and `public.shipping_tracking_events` with `ENABLE` + `FORCE ROW LEVEL SECURITY`, deduplication constraints, and `idx_shipments_active_tracking`.
- **Schema Totals:** `47` Flyway migrations (`V001`–`V047`, earlier migrations untouched), **`64`** tenant-scoped `FORCE RLS` tables (`PostgresRlsAndContextIsolationIntegrationTest`: `65/65`), runtime role `app_runtime` remains non-superuser and non-`BYPASSRLS`.

### 3.2 API Surface & Contract Synchronization

- **`MerchantShippingConnectionController`** (`/api/v1/merchant/integrations/shipping`): `GET`, `PUT`, `POST /test`, `POST /{connectionId}/disable`.
- **`MerchantShiprocketController`** (`/api/v1/merchant/shipments`): `GET /{shipmentId}/shiprocket/serviceability`, `POST /{shipmentId}/shiprocket/create`, `POST /{shipmentId}/shiprocket/assign-awb`, `POST /{shipmentId}/shiprocket/schedule-pickup`.
- **`MerchantShipmentLifecycleController`** (`/api/v1/merchant/shipments`): `GET /{shipmentId}/tracking`, `POST /{shipmentId}/exception`, `POST /{shipmentId}/rto`, `POST /{shipmentId}/manual-fallback`.
- **`ShippingWebhookController`** (`/api/v1/webhooks/shipping`): `POST /{connectionRef}` (pre-tenant `x-api-key`, `X-Tenant-Id` rejected, `413` payload size cap).
- **OpenAPI & TypeScript SDK:** Verified synchronized with `OpenApiContractSyncTest` (`1/1`) and `pnpm openapi:check` (zero drift).

---

## 4. Security, Financial & Concurrency Guarantees

- **Zero External HTTP Inside DB Transactions:** Shiprocket token acquisition, serviceability checks, order creation, AWB assignment, pickup requests, and tracking API calls execute outside open PostgreSQL transactions using short `INITIATING` leases and short finalize transactions.
- **Ambiguous Timeout & Lease Safety:** Timeout ambiguity records uncertain state, reconciles by channel/order reference before retrying, and blocks `disable` / `manual-fallback` until ambiguity resolves.
- **Credential Hygiene & Webhook Authentication:** Credentials and webhook secrets use AAD-bound envelope encryption; rotated webhook secrets honour a 24-hour grace period with constant-time comparison; startup validator fails closed in production if insecure overrides or missing KEK are configured (`ShippingInfrastructureUnitTests.startupValidatorFailsClosedInProdWhenInsecureOverridesOrMissingKek`).
- **Monotonic Tracking & Critical API Confirmation:** Webhook statuses cannot regress completed delivery states (`DELIVERED` / `RTO_DELIVERED`), and terminal webhook delivery states require Shiprocket API confirmation (`ShippingWebhookAndReconciliationIntegrationTest.webhookRequiresApiConfirmationForDeliveryKeepsCodDueIndependentAndPreventsRegression`).
- **Dispatch Invoicing, Stock & COD Independence:** Stock deduction (`ALLOCATED -> SOLD`, plus add-on components) and sequential ADR-009 dispatch invoice issuance stay strictly tied to dispatch; RTO delivery transitions do not perform blind stock restock, automatic prepaid refunds, or automatic COD settlement mutations (explicitly deferred to Phase 7C).

---

## 5. Golden Scenarios A–I Coverage

| Scenario | Scope Verified | Test Suite & Method |
|---|---|---|
| **A** | Merchant shipping connection CRUD, AAD-bound encryption, rotation precondition, health test, disablement, pre-tenant lookup | `ShippingInfrastructureUnitTests` (`envelopeEncryptionBindsTenantConnectionVersionAndModeInAad`), `MerchantShippingConnectionIntegrationTest` (`lifecycleEncryptionRotationValidationDisableAndPreTenantLookup`) |
| **B** | Full Shiprocket flow: cached auth token, 401 refresh, credential rotation, serviceability, create, AWB assign, pickup, dispatch stock & invoice deferral | `ShiprocketOrchestrationIntegrationTest` (`fullShiprocketFlowCachesTokenRefreshesOn401RotatesCredentialsAndDefersStockAndInvoiceUntilDispatch`) |
| **C** | Partial Shiprocket shipments on one prepaid order: independent remote shipments/AWBs and two dispatch invoices summing to exact `grandTotalPaise` | `ShiprocketOrchestrationIntegrationTest` (`partialShiprocketShipmentsAndConcurrentMultiTenantCallsIsolateProvidersAndInvoices`) |
| **D** | Timeout ambiguity recovery by `channel_order_id`, disablement guard during ambiguity, not-found safe retry | `ShiprocketOrchestrationIntegrationTest` (`timeoutAmbiguityReconcilesByChannelOrderIdBlocksDisableDuringAmbiguityAndHandlesNotFoundRetry`) |
| **E** | Concurrent `shiprocket/create` lease enforcement (at-most-once execution), `TEST`/`LIVE` mode isolation, RBAC & tenant lifecycle enforcement | `ShiprocketOrchestrationIntegrationTest` (`concurrentCreateExecutesAtMostOnceAndEnforcesModeIsolationRbacAndTenantStatus`), `MerchantShippingConnectionIntegrationTest` (`rbacStepUpAndTenantStatusBoundaries`) |
| **F** | Webhook `x-api-key` verification, 24-hour previous-secret grace window, deduplication, payload conflict detection | `ShippingWebhookAndReconciliationIntegrationTest` (`webhookAuthRotationGraceBoundsDeduplicationAndConflictDetection`) |
| **G** | Monotonic tracking status mapping, webhook delivery confirmation via Shiprocket API, non-regression, COD `DUE` preservation | `ShippingInfrastructureUnitTests` (`shiprocketStatusMappingEnforcesMonotonicNonRegressionAndCriticalApiConfirmation`), `ShippingWebhookAndReconciliationIntegrationTest` (`webhookRequiresApiConfirmationForDeliveryKeepsCodDueIndependentAndPreventsRegression`) |
| **H** | Worker reconciliation recovery of timeout creates, delivery exceptions, RTO delivery without blind restock or automatic refunds, manual outage fallback, ambiguity guard | `ShippingWebhookAndReconciliationIntegrationTest` (`reconciliationRecoversTimeoutCreateTransitionsExceptionToRtoDeliveredAndPreservesStock`), `ShipmentExceptionsRtoAndFallbackIntegrationTest` (`exceptionRecoveryAndRtoReceiptPreserveCodIndependenceZeroAutoRefundsAndNoBlindRestock`, `manualFallbackBlocksWhileAmbiguousWorksDuringOutageBlocksShiprocketAndEnforcesRbacAndTenantStatus`) |
| **I** | Concurrent multi-tenant Shiprocket creates across `kitroom` and `loomcraft` with isolated tokens, shipments, tracking, and invoices | `ShiprocketOrchestrationIntegrationTest` (`partialShiprocketShipmentsAndConcurrentMultiTenantCallsIsolateProvidersAndInvoices`) |

---

## 6. Final Verification Evidence

### 6.1 Full Backend Regression (`clean verify`)

- **Total Backend Tests:** **`584/584` passed across `101` Surefire suites (`0` failures, `0` errors, `0` skipped)**
- **Key Phase 7 & Platform Suites:**
  - `ShippingInfrastructureUnitTests`: `4/4`
  - `MerchantShippingConnectionIntegrationTest`: `2/2`
  - `ShiprocketOrchestrationIntegrationTest`: `4/4`
  - `ShippingWebhookAndReconciliationIntegrationTest`: `3/3`
  - `ShipmentExceptionsRtoAndFallbackIntegrationTest`: `2/2`
  - `FulfilmentAndInvoiceDomainUnitTests`: `5/5`
  - `FulfilmentLifecycleAndConcurrencyIntegrationTest`: `4/4`
  - `FulfilmentAndInvoiceSecurityIntegrationTest`: `2/2`
  - `PostgresRolesAndFlywayIntegrationTest`: `9/9`
  - `PostgresRlsAndContextIsolationIntegrationTest`: `65/65` (`64` `FORCE RLS` tables)
  - `CatalogMigrationUpgradeIntegrationTest`: `1/1`
  - `PopulatedV042ToV043UpgradeIntegrationTest`: `1/1`
  - `ModuleArchitectureTests`: `2/2`
  - `OpenApiContractSyncTest`: `1/1`
- **Build & Static Analysis:** Spotless clean (`722` Java + `7` format files), Checkstyle `0` violations, CycloneDX SBOM `184` components (`apps/backend/target/bom.json`), repackaged boot JAR `101,555,477` bytes.

### 6.2 Workspace & Contract Gates

- `pnpm openapi:check`: passed (`OpenApiContractSyncTest` `1/1`, zero drift)
- `pnpm -r peers check`: passed
- `pnpm typecheck`: passed (`6` workspace projects)
- `pnpm lint`: passed
- `pnpm test`: passed (`19/19` across `6` Vitest projects)
- `pnpm -r build`: passed (`6` workspace projects)
- `pnpm audit --audit-level=high`: exit `0` (`1` low vulnerability retained from prior baseline)
- `pnpm format:check`: passed
- `git diff --check`: passed

### 6.3 Persistent Compose PostgreSQL Upgrade (`V043 -> V047`)

- **Pre-Upgrade Backup:** Logical `pg_dump` backup (`343,624` bytes) written outside the Git workspace (`commerceos-v043-backup.sql`); pre-upgrade state recorded at `43` migrations, `56` `FORCE RLS` tables, `tenants=2`, `products=2`, `orders=0`.
- **Run 1 (`--spring.profiles.active=local`):** Flyway applied `044`, `045`, `046`, `047` cleanly (`now at version v047` in `00:01.084s`), started in `18.181`s, `/actuator/health` returned HTTP `200` (`{"groups":["liveness","readiness"],"status":"UP"}`).
- **Run 2 (Idempotent Restart & Verification):** Flyway reported `Schema "public" is up to date. No migration necessary.`, started in `16.711`s, `/actuator/health` returned HTTP `200`. Post-upgrade PostgreSQL checks verified **`47`** migrations, **`64`** `FORCE RLS` tables, preserved rows (`tenants=2`, `products=2`, `orders=0`), `app_runtime` role check (`1`), zero `DELETE`/`TRUNCATE` grants on shipping/fulfilment tables (`0`), and verified checksums for `043` (`1568031015`), `044` (`943657743`), `045` (`326444898`), `046` (`1539351135`), and `047` (`847947452`).

---

## 7. Retained Open Gates & Phase 7C Readiness

- **Preserved External / Governance Gates (Unchanged):**
  - `REAL_RAZORPAY_TEST_VERIFICATION_PENDING` (plus LIVE Razorpay credentials)
  - `REAL_SHIPROCKET_VERIFICATION_PENDING` (embedded mock HTTP integration verified locally; live sandbox credentials pending)
  - `MAIN_PROTECTED=False` (GitHub branch protection remains a manual owner/admin task)
  - Commercial, legal, and production infrastructure gates (`R-02`..`R-05`, `R-07`)
  - `1` low transitive development dependency advisory (`pnpm audit --audit-level=high` exits `0`)
- **Next Phase Boundary (`Phase 7C`):** Return requests (`return_requests`), restocking workflows, general refund orchestration, and `CREDIT_NOTE` issuance remain cleanly separated and deferred to Phase 7C.
