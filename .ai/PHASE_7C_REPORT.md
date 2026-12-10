# Phase 7C Incremental Report

## 7C.1 — Order cancellation lifecycle and eligibility

Implemented locally on 2026-12-10. `V048__order_cancellation_requests.sql` adds tenant-scoped, FORCE-RLS cancellation evidence with immutable requested-scope snapshots, reviewer evidence, optimistic versions, durable idempotency reference, financial recovery reference, RLS policy, indexes, restricted runtime grants, and terminal-state constraints.

The cancellation service supplies one locked application path for shopper auto-cancellation, merchant-initiated cancellation, and merchant review. `PENDING_PAYMENT` and `CONFIRMED` requests apply automatically; `PROCESSING` requests enter `PENDING_REVIEW`. Packing now transitions an order from `CONFIRMED` to `PROCESSING` before the shipment is marked packed, closing the stale pre-pack eligibility race. Order-item cancellation updates reduce only eligible allocated quantity and prevent dispatch from exceeding the remaining allowance.

Allocated cancellation uses the inventory reservation port: it locks the allocation group and rows, releases only attributable base/component commitments through `ALLOCATE_RELEASE` ledger movements, does not increase `on_hand`, and is idempotent via cancellation-scoped movement keys. Full allocation release marks the group/lines released; partial release reduces only retained allocated commitments. Unpaid pending orders release active stock and coupon reservations. Consumed coupons are deliberately not restored.

Captured prepaid orders create an existing durable `refunds` obligation through an orders-owned outbound port implemented in payments; cancellation reports `RECOVERY_REQUIRED`, never `REFUNDED`. The exact cancellation amount uses immutable order-line snapshots, rejects unsafe non-integral partial allocation, and makes no provider call in the cancellation transaction. COD has no cancellation refund path. Issued invoices are untouched.

APIs added:

- `POST /api/v1/account/orders/{orderId}/cancellation-requests`
- `POST /api/v1/merchant/orders/{orderId}/cancel`
- `GET /api/v1/merchant/orders/{orderId}/cancellation-requests`
- `POST /api/v1/merchant/cancellations/{requestId}/approve`
- `POST /api/v1/merchant/cancellations/{requestId}/reject`

Shopper access reuses verified account/guest order ownership. Merchant operations require `ORDER_CANCEL_APPROVE` (or `ORDER_VIEW` for listing), live membership revalidation, tenant-bound request headers, durable idempotency, audit, and transactional outbox events. Dependency direction was checked with Spring Modulith: checkout and payments implement orders-owned ports, avoiding new module cycles.

Verification closure on 2026-12-10 reused checkpoint `05bdf774112acc8affacb6472b67ccab495c3aa4`; no cancellation subsystem was recreated. Checkstyle remediation kept the same transaction and lock boundaries while extracting cancellation/inventory helpers. Targeted tests then exposed and corrected three concrete integration defects: shopper cancellation now authorizes within the tenant transaction, stock-movement persistence maps the historical `SHOPPER_USER` value correctly, and cancellation blocks when a shipment has an external provider identity or unresolved provider operation. The guard locks shipments after the order lock and performs no provider I/O.

Local verification passed with Docker Desktop/Testcontainers running (the original blocker was that Docker Desktop was stopped):

- `FulfilmentLifecycleAndConcurrencyIntegrationTest` 8/8, including automatic and reviewed cancellation, base/component commitment release without on-hand mutation, coupon/COD/invoice invariants, provider-state blocking, IDOR/RBAC/cross-order-item rejection, rollback atomicity, and deterministic cancellation races with cancellation, shipment creation, packing, dispatch, review, and order confirmation.
- `PaymentCaptureProcessingIntegrationTest` 6/6, including a real captured payment followed by explicit cancellation: exactly one durable `refunds(REQUESTED, ORDER_CANCELLATION)` obligation is retained and replay cannot duplicate it. Existing ADR-011 late-capture coverage remains in that suite.
- `CatalogMigrationUpgradeIntegrationTest` 1/1: populated incremental database migration stops at V047, then applies exactly V048; cancellation RLS, runtime delete denial, and both tenant-scoped foreign keys are asserted.
- Previously targeted PostgreSQL isolation and Flyway checks passed 80/80: `PostgresRlsAndContextIsolationIntegrationTest` 66/66 (including cancellation table direct cross-tenant/missing-context/pool reuse protection), `OrderCancellationPolicyUnitTests` 5/5, and `PostgresRolesAndFlywayIntegrationTest` 9/9. Fresh migration validates 48 scripts through V048; the actual FORCE RLS table count is 65.
- Final static/module checks passed: backend compilation; Spotless; Checkstyle (0 violations); `ModuleArchitectureTests` 2/2; and `OrderCancellationPolicyUnitTests` 5/5. `pnpm openapi:check` passed (`OpenApiContractSyncTest` 1/1), as did `pnpm typecheck` (6 projects) and `pnpm format:check`; generated OpenAPI and TypeScript client include the shopper/merchant cancellation routes and DTOs.

No external Shiprocket or Razorpay operation was attempted. The persistent Compose database remains intentionally at V047; its final V048 upgrade remains Phase 7C.6 work.

Deferred to later 7C checkpoints: physical return lifecycle, reverse logistics, restock/quarantine decisions, credit notes, a general merchant refund workflow, and storefront/merchant UI. `7C.2` has not been started. Subject to the required closure-commit remote CI, the returns and inspection subsystem is safe to begin; no Phase 7C.2 implementation occurred here.
