# CommerceOS — Phase 9C Report

Last updated: 2026-12-24

## Recovery-aware preflight

- `main` and `origin/main` are synchronized at `6d224589223d3a0a5f1e34df02dccd2608d2738f`.
- Working tree was clean before Phase 9C work began.
- Phase 9B closure evidence is now recorded: `6d22458`, GitHub Actions `51549778385`, five of five jobs successful.
- Compose PostgreSQL, Redis, and MinIO are healthy. No persistent service or database mutation has been made.

## Backend contract audit

| Endpoint | Method | Permission | Parameters / request | Response | Concurrency / idempotency | Checkpoint |
|---|---|---|---|---|---|---|
| `/merchant/inventory` | GET | `INVENTORY_MANAGE` or `INVENTORY_FULFILMENT_ADJUST` | `locationId`, `variantId`, `lowStock`, keyset `cursor`, `limit` 1–100 | `InventoryPageResponse` | tenant-bound cursor | 9C.1 |
| `/merchant/inventory/{inventoryId}` | GET | same read permissions | inventory ID | `InventoryItemResponse`, ETag | read snapshot version | 9C.2 |
| `/merchant/inventory/{inventoryId}/movements` | GET | same read permissions | keyset `cursor`, `limit` | `StockMovementPageResponse` | tenant-bound cursor | 9C.2 |
| `/merchant/inventory/adjustments` | POST | `INVENTORY_MANAGE` or scoped `INVENTORY_FULFILMENT_ADJUST` | signed integer delta, reason code, nonblank reason ≤300, operation key ≤128 | `InventoryAdjustmentResponse` | idempotent operation key; commitment-floor `409` | 9C.3 |

The API does not support server-side title/SKU search, stock-status filters beyond `lowStock`, sort selection, movement date/type filters, or adjustment `If-Match`. The dashboard must not emulate unsupported server filtering from unbounded data.

## 9C.1 — in progress

- Added tenant-scoped inventory list adapter and lazy protected `/inventory` route.
- Implemented the supported low-stock filter, cursor pagination, clear/retry/recovery states, and honest current-page product/SKU filtering.
- Displays authoritative on-hand, reserved, allocated, quarantine, available, threshold, status, and update time. No backend or schema changes.
- Focused test `inventory-list-9c1.test.tsx`: 3/3 passing.
- Completed local gates: Prettier, peer check, workspace typecheck, ESLint, workspace Vitest, workspace production build, OpenAPI check, and `pnpm audit --audit-level=high` (0 high/critical; existing 1 low and 1 moderate advisory).
- OpenAPI verification used a disposable Testcontainers PostgreSQL database and validated 61 migrations; no production code, schema, or generated OpenAPI contract changed.
- Pending: review the final diff, commit, push, and wait for the exact five-job CI run.
