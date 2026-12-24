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

## 9C.1 — complete

- Added tenant-scoped inventory list adapter and lazy protected `/inventory` route.
- Implemented the supported low-stock filter, cursor pagination, clear/retry/recovery states, and honest current-page product/SKU filtering.
- Displays authoritative on-hand, reserved, allocated, quarantine, available, threshold, status, and update time. No backend or schema changes.
- Focused test `inventory-list-9c1.test.tsx`: 3/3 passing.
- Completed local gates: Prettier, peer check, workspace typecheck, ESLint, workspace Vitest, workspace production build, OpenAPI check, and `pnpm audit --audit-level=high` (0 high/critical; existing 1 low and 1 moderate advisory).
- OpenAPI verification used a disposable Testcontainers PostgreSQL database and validated 61 migrations; no production code, schema, or generated OpenAPI contract changed.
- Commits: `bb56c4c` (implementation) and `0ded914` (CI lint correction).
- Remote CI: `51558630118`, **5/5 passed** (hygiene 11s; frontend 2m47s; OpenAPI 1m31s; backend 18m13s; SCA 3m43s).
- Database upgrade: `NOT_APPLICABLE — FRONTEND INTEGRATION ONLY`; disposable OpenAPI verification applied 61 migrations. Persistent Compose services were not mutated.

## 9C.2 — in progress

- Added a protected `/inventory/:inventoryId` detail route, authoritative balance view, tenant-scoped inventory detail/movement query keys, and read-only cursor-paginated immutable movement history.
- Contract boundary preserved: movement date/type filtering and ledger mutation are not supported by the backend and are not represented in the UI.
- Detail now shows signed per-bucket movement changes and authoritative resulting balances, handles invalid movement cursors, and links to the product only with `CATALOG_READ`. Corrected on-hand/quarantine descriptions to match `InventoryBalance`.
- Merchant dashboard: 76/76 Vitest tests across 14 files after the final test additions. The other projects' prior unchanged results total 258 tests across 58 files, for 334 tests across 72 files in the combined evidence. Workspace typecheck, lint and 6/6 production builds passed.
- `InventoryLedgerAndConcurrencyIntegrationTest`: 3/3 passed against disposable PostgreSQL and Redis; exercises reservation, allocation, dispatch, return and quarantine ledger scenarios in the backend.
- `LIVE_9C2_INVENTORY_HISTORY_OK`: real backend and disposable clone; real quarantine transfer (`-1` on-hand and `+1` quarantine), displayed balance compared with backend, real movement pagination, two cross-tenant `404` responses, direct link after reload, workspace switching, keyboard table scrolling, 8 viewport widths without document overflow, zero axe violations in both workspaces, and unchanged persistent database snapshot (`V061`, 61 successful migrations, 0 failed, 80 FORCE RLS).
- Expanded real quarantine run exposed axe `scrollable-region-focusable` on the shared table wrapper; fixed by making the labeled scroll region keyboard focusable. Arrow scrolling passed after waiting for browser scroll animation.
- `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck`, `pnpm lint`, `pnpm test` (then merchant-only rerun after test additions), `pnpm build`, `pnpm audit --audit-level=high`, and `git diff --check` passed; 0 high/critical npm advisories, 1 moderate and 1 low. OpenAPI and generated contract unchanged; reuse prior 9C.1 contract evidence and mandatory remote contract job.
- No 9C.2 commit or push yet. Next: review and stage changes; commit and push, then wait for all five jobs for its exact SHA. 9C.3 remains **NOT STARTED**.

| Acceptance | Status | Evidence |
|---|---|---|
| C21–C24 | PASS | Live listing/detail and direct link, authoritative balance comparison; SKU identifies the variant. Variant attributes and lifecycle are not present in the inventory DTO. |
| C25–C26 | PASS | Live persisted initial/quarantine history and signed bucket changes; detail Vitest tests. |
| C27–C31 | PASS | PostgreSQL `InventoryLedgerAndConcurrencyIntegrationTest` applies reservation, allocation, dispatch, return and quarantine; UI tests separately verify bucket presentation. |
| C32 | PASS | Real API cursor pages have distinct movements; UI cursor navigation tested. |
| C33 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Movement API exposes no type/date filters. |
| C34–C37 | PASS | Detail tests cover empty history, unknown type, retry and read-only rows; backend ledger is immutable. |
| C38–C39 | PASS | Real cross-tenant detail/history return `404`; live workspace switch and delayed-response isolation test. |
| C40 | PASS | Two live axe checks report zero violations, eight widths show no document overflow, keyboard scroll works; Kitroom/Loomcraft and mobile screenshots inspected. |
| C41 | PASS | Before/after snapshots in `docs/evidence/phase-9c/9c2-inventory-history-verification.json` match; no persistent DB upgrade or Redis flush. |
