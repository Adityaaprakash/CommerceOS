# Phase 7C Incremental Report

| Checkpoint | Implementation | Tests | Git | CI | Status |
|---|---|---|---|---|---|
| 7C.1 | Complete | Passed (`8/8` + `6/6`) | Pushed (`478e688`) | Passed (`5/5`) | Closed |
| 7C.2-V1 | Complete | Passed (`2/2` ClamAV + S3) | Pending closure | Pending | Complete |
| 7C.2-V2 | Complete | Passed (Rollback + Audit/Outbox) | Pending closure | Pending | Complete |
| 7C.2-V3 | Complete | Passed (`72/72` RLS + RBAC/IDOR) | Pending closure | Pending | Complete |
| 7C.2-V4 | Complete | Passed (`12/12` + `2/2` Concurrency) | Pending closure | Pending | Complete |
| 7C.2 closure | Complete | Passed | Pushed (`d8d58d8`, `9a1e30f`) | Passed (`5/5` CI `49225388072`) | Closed |
| 7C.3 | Complete | Passed (`3/3` + `98/99` prior + `2/2` Modulith) | Pushing | Pending | Closing |
| 7C.4 | Pending | Pending | Pending | Pending | Pending |
| 7C.5 | Pending | Pending | Pending | Pending | Pending |
| 7C.6 | Pending | Pending | Pending | Pending | Pending |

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

## 7C.2 — Return lifecycle, receipt, inspection, private evidence and closure

`V049__return_requests_and_inspection.sql`, `V050__return_resolution_obligations.sql`, `V051__return_evidence_upload_metadata.sql`, and `V052__allow_rto_returned_quantity.sql` deliver tenant-scoped `return_requests`, `return_items`, `return_receipts`, `return_inspections`, `return_evidence`, and `return_resolution_obligations` with composite tenant foreign keys, `FORCE ROW LEVEL SECURITY` (`71` tables total across `52` migrations), and least-privilege `app_runtime` permissions (zero `DELETE` grants).

Verified implementation & remediation guarantees:

- **Lifecycle, inventory disposition & RTO receipt:** Delivered-order return eligibility (`policy_snapshot` origin), restricted customized-item returns (`DEFECTIVE`/`DAMAGED`/`INCORRECT_ITEM` only; `QUARANTINE`-only disposition), physical receipt without sellable stock increase, inspection disposition (`RETURN_RESTOCK` / `RETURN_QUARANTINE`), durable `PENDING` resolution obligations preserving source shipment/invoice references, and merchant-confirmed `RETURNED_TO_ORIGIN` physical receipt via `OrderReturnRtoPort` without blind restock or automatic refund/COD mutation.
- **Remediation from V1/V4 verification:** `ReturnEvidenceService.completeAuthorized` runs real ClamAV malware scanning before magic-byte signature validation so EICAR uploads fail directly at malware scanning and purge quarantine objects; `OrderReturnService` and `ReturnRequestJdbcRepository` separate committed ordinary (`shipment_id IS NULL`) vs RTO (`shipment_id IS NOT NULL`) return accounting while bounding total committed quantity to `shipped_qty` without double-counting partially inspected returns.
- **V1 — Private Evidence (`ReturnEvidenceSecurityAndClamAvIntegrationTest`, `2/2`):** Verified authorized shopper, verified-guest token, and merchant uploads (`image/jpeg`, `image/png`, `application/pdf`), real `ClamAV 1.5.5` clean promotion & EICAR malware rejection, signature/size tampering rejection with quarantine deletion, 5-minute signed download URLs (`Cache-Control: no-store`), anonymous S3 `403`, and cross-shopper/cross-tenant/unauthorized-merchant rejection.
- **V2 — Rollback & Audit/Outbox (`FulfilmentLifecycleAndConcurrencyIntegrationTest`, `ShipmentExceptionsRtoAndFallbackIntegrationTest`):** Verified full PostgreSQL transaction rollback across both `RESTOCKABLE` and `QUARANTINE` inspection failures (zero leftover inventory balance, stock movement, inspection, return status, resolution obligation, audit, or outbox rows), plus rejection (`RETURN_REJECTED`) and RTO (`RETURN_RTO_ASSOCIATED`, `RETURN_RECEIVED`) audit/outbox invariants.
- **V3 — Security & RLS (`PostgresRlsAndContextIsolationIntegrationTest` `72/72`, `FulfilmentLifecycleAndConcurrencyIntegrationTest`):** Verified direct native-SQL `FORCE RLS`, missing-context fail-closed, cross-tenant composite FK rejection, runtime `DELETE`/`TRUNCATE` denial, HikariCP PID pool reuse across all `6` return tables (`71` tenant tables total), plus shopper/tenant IDOR, cross-order item injection, `SUPPORT`/`CATALOG` `403`, historical `policy_snapshot` provenance, customized quarantine rules, `RESTRICTED` continuity, and `SUSPENDED` blocking.
- **V4 — Deterministic Concurrency (`FulfilmentLifecycleAndConcurrencyIntegrationTest` `12/12`):** Verified synchronized `CountDownLatch` races across concurrent requests, approvals, duplicate receipts, `RESTOCKABLE` vs `QUARANTINE` dispositions, concurrent ordinary vs split-RTO returns, cancellation vs delivery, shared inventory locks across distinct orders, and concurrent multi-tenant inspection.
- **Static & Contract Verification:** Spotless clean, Checkstyle `0` violations, `OrderReturnPolicyUnitTests` `2/2`, `ModuleArchitectureTests` `2/2`, `OpenApiContractSyncTest` `1/1`, `pnpm openapi:check`, `pnpm typecheck` (`6` projects), and `pnpm format:check` pass. Persist Compose stays at `V047` until `7C.6`.

## 7C.3 — Equal-price exchanges, replacement orders and fallback refund obligations

`V053__exchanges_and_replacement_orders.sql` delivers tenant-scoped `exchanges` (with composite tenant foreign keys to `return_requests`, `return_items`, `return_resolution_obligations`, original `orders`/`order_items`, and linked `replacement_order_id`, active partial unique indexes, `FORCE ROW LEVEL SECURITY` across `72` tenant tables / `53` migrations, zero `DELETE` grants for `app_runtime`), extends `return_resolution_obligations` (`EXCHANGE_CREATED`, `REFUND_FALLBACK_PENDING`, `REFUND_RESERVED`, `RESOLVED`, `CANCELLED` + `resolved_reference_id`, `resolved_at`), and extends `return_requests.status` + `chk_return_requests_review` to permit `RESOLVED`.

Implemented guarantees:

- **Strict Equal-Price Exchange Orchestration (`OrderExchangeService`):** Authorizes verified shoppers/guests and `ORDER_CANCEL_APPROVE` merchants (with `RESTRICTED` tenant continuity), locks `return_requests -> original order -> order_items -> return_items -> return_resolution_obligations` in deterministic order, validates active published target variants and customization selections via `CatalogReadFacade.inspectAndValidateExchangeTarget`, enforces exact `configuredUnitPricePaise` parity (`409` on mismatch), and preserves original `order_items`, `invoices`, `coupons`, and `payment_transactions` immutability.
- **Fresh Stock & `OPTION_COMPONENT` Allocation + Stock-Unavailable Fallback (`InventoryReservationPort.reserveAndAllocateDirectIfAvailable`):** Allocates fresh base and `OPTION_COMPONENT` stock at origin directly under sorted `inventory_items` locks without reusing returned/quarantined units. On insufficient fresh stock, returns without inserting orphan replacement orders or reservations and transitions `exchanges` to `STOCK_UNAVAILABLE_REFUND_FALLBACK` (`return_resolution_obligations.status = 'REFUND_FALLBACK_PENDING'`).
- **Replacement Lifecycle, Fulfilment & Cancellation Rollback:** Linked zero-total replacement orders (`CONFIRMED`, `parent_order_id`, `exchange_id`, `grand_total_paise = 0`) carry fresh `stock_reservation_groups` and fulfilment into `COMPLETED` + zero-total dispatch invoice + `ExchangeStatus.COMPLETED`. Cancelling an undispatched replacement order via `OrderCancellationService` releases allocated commitments without bogus refunds and restores `originalOrderItem.replacement_qty` and the pending resolution obligation cleanly.
- **Verification:** Passed `OrderExchangeIntegrationTest` (`3/3`: happy-path component replacement + zero-total fulfilment + idempotency/payload conflict, unequal-price rejection + `STOCK_UNAVAILABLE_REFUND_FALLBACK` without orphans, `CountDownLatch` concurrent exchange race `[200, 409]`, undispatched replacement cancellation rollback, `RESTRICTED` continuity, cross-shopper/tenant IDOR), `ModuleArchitectureTests` (`2/2`), Spotless, Checkstyle (`0` violations), and prior to the `CatalogReadFacade` boundary encapsulation `PostgresRlsAndContextIsolationIntegrationTest` (`73/73` across `72` tables), `PostgresRolesAndFlywayIntegrationTest` (`9/9`), `CatalogMigrationUpgradeIntegrationTest` (`1/1`), `PopulatedV042ToV043UpgradeIntegrationTest` (`1/1`), `FulfilmentLifecycleAndConcurrencyIntegrationTest` (`12/12`), `OpenApiContractSyncTest` (`1/1`), `pnpm openapi:check`, `pnpm typecheck` (`6` projects), `pnpm format:check`, and `BAD_SQL_COUNT=0`. Persistent Compose stays at `V047` until `7C.6`.
