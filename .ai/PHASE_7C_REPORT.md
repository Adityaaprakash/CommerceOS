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

Verification completed locally: backend compilation passed; Spotless passed; Checkstyle reported zero violations; `ModuleArchitectureTests` passed (2 tests). Docker Desktop was restored (the prior failure was a stopped Desktop service), and `PostgresRolesAndFlywayIntegrationTest` passed 9/9 using PostgreSQL 16.15 Testcontainers: fresh migration validates 48 scripts through V048, with the updated runtime-role/RLS assertions. No external Shiprocket/Razorpay operation was attempted.

Deferred to later 7C checkpoints: physical return lifecycle, reverse logistics, restock/quarantine decisions, credit notes, a general merchant refund workflow, and storefront/merchant UI. `7C.2` has not been started.
