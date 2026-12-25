# CommerceOS — Phase 9C Report

Last updated: 2026-12-25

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

## 9C.2 — complete

- Added a protected `/inventory/:inventoryId` detail route, authoritative balance view, tenant-scoped inventory detail/movement query keys, and read-only cursor-paginated immutable movement history.
- Contract boundary preserved: movement date/type filtering and ledger mutation are not supported by the backend and are not represented in the UI.
- Detail now shows signed per-bucket movement changes and authoritative resulting balances, handles invalid movement cursors, and links to the product only with `CATALOG_READ`. Corrected on-hand/quarantine descriptions to match `InventoryBalance`.
- Merchant dashboard: 76/76 Vitest tests across 14 files after the final test additions. The other projects' prior unchanged results total 258 tests across 58 files, for 334 tests across 72 files in the combined evidence. Workspace typecheck, lint and 6/6 production builds passed.
- `InventoryLedgerAndConcurrencyIntegrationTest`: 3/3 passed against disposable PostgreSQL and Redis; exercises reservation, allocation, dispatch, return and quarantine ledger scenarios in the backend.
- `LIVE_9C2_INVENTORY_HISTORY_OK`: real backend and disposable clone; real quarantine transfer (`-1` on-hand and `+1` quarantine), displayed balance compared with backend, real movement pagination, two cross-tenant `404` responses, direct link after reload, workspace switching, keyboard table scrolling, 8 viewport widths without document overflow, zero axe violations in both workspaces, and unchanged persistent database snapshot (`V061`, 61 successful migrations, 0 failed, 80 FORCE RLS).
- Expanded real quarantine run exposed axe `scrollable-region-focusable` on the shared table wrapper; fixed by making the labeled scroll region keyboard focusable. Arrow scrolling passed after waiting for browser scroll animation.
- `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck`, `pnpm lint`, `pnpm test` (then merchant-only rerun after test additions), `pnpm build`, `pnpm audit --audit-level=high`, and `git diff --check` passed; 0 high/critical npm advisories, 1 moderate and 1 low. OpenAPI and generated contract unchanged; reuse prior 9C.1 contract evidence and mandatory remote contract job.
- 9C.2 committed and pushed as `41b921f970670dce4fa723503cf1a74e6ed23960`; GitHub Actions run `51612176368` passed all five jobs.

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

## 9C.3 — in progress

- Focused contract review: `POST /merchant/inventory/adjustments` accepts a signed 32-bit `quantityDelta`, required `reasonCode`, required nonblank `reason` (maximum 300 characters) and required client operation key (maximum 128). It has no `If-Match` or expected-version request field. PostgreSQL row locking serializes deltas; identical operation keys replay, and changed payloads conflict. Commitment-floor failures use HTTP `409 STOCK_UNAVAILABLE`; invalid negative balances or arithmetic overflow use `422 VALIDATION_FAILED`.
- `RESTOCK` and `COUNT_CORRECTION` require `INVENTORY_MANAGE`; `DAMAGE_WRITE_OFF` requires `INVENTORY_FULFILMENT_ADJUST`. Only on-hand adjustments are in scope for the UI; quarantine operations remain outside 9C.3. FULFILMENT receives the scoped adjustment permission; CATALOG and FINANCE do not have inventory access; OWNER and MANAGER have inventory management. Extra grants are restricted to three non-inventory permissions for MANAGER.
- Implemented shared dialog on list/detail, signed integer and reason validation, tenant-scoped invalidation, scoped permissions, 409 recovery, duplicate-submit guard and uncertain-outcome handling. Focused inventory Vitest run passed 16/16 tests; merchant typecheck, feature lint and production build passed.
- `LIVE_9C3_INVENTORY_ADJUSTMENTS_OK` passed against a disposable PostgreSQL clone and separate Redis. A reservation was created through the explicitly invoked test-only `Live9c3ReservationFixture` domain workflow; reducing below commitments returned `409 STOCK_UNAVAILABLE` and left balances, movements, orders, payments and shipments unchanged. Concurrent `+3` and `-1` from two independent sessions reconciled to `+2`, exactly two ledger movements and two audit records. A simulated lost response after a committed `+1` produced exactly one request and one new movement; the UI reported uncertainty and disabled resubmission. Fulfilment restock was `403`, cross-tenant mutation `404`, and a Loomcraft adjustment succeeded without changing Kitroom.
- Dialog axe checks: 0 violations in each tenant; 8 viewport widths had no document overflow, keyboard focus remained trapped and restored on Escape, and no unexpected page or console errors occurred. Kitroom, conflict, mobile and Loomcraft screenshots were inspected.
- `pnpm test`: **341/341 tests across 73 files** (83/83 merchant across 15 files; 237/237 storefront across 54 files). One heavily contended run timed out in existing/new UI tests; a subsequent run found a test fixture initialized before the workspace cache purge. The fixture was corrected and the full suite passed. `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (6/6), `pnpm lint`, `pnpm build` (6/6), `pnpm audit --audit-level=high` (0 high/critical, 1 moderate, 1 low), and `pnpm openapi:check` passed. Backend Spotless/Checkstyle passed; targeted adjustment, concurrency and role-matrix tests passed **115/115** across 3 suites. No backend production or schema changes; no full local backend regression was repeated.
- Latest persistent snapshots match: tenants 2, published products 9, orders 0, carts 31, shoppers 4, merchant users 0, memberships 0, 13 stock rows, on-hand 135, reserved/allocated/quarantine 0, stock-version sum 13, reservation groups/lines/allocated lines 0, 13 movements, 0 adjustments, 83 audit rows, `V061`, 61 successful and 0 failed migrations, 80 FORCE RLS tables. Disposable containers were removed; persistent Redis, MinIO and existing backups were not modified. Database upgrade: `NOT_APPLICABLE — FRONTEND INTEGRATION ONLY`.
- Recovery follow-up: session `14524` completed successfully with `LIVE_9C3_INVENTORY_ADJUSTMENTS_OK`, expanded reservation counts and an inspected lost-response warning screenshot. No production code or build artifact changed. Formatting, targeted script lint and diff checks passed. Next: review and commit the intended files, push, then find the exact SHA's run with `gh run list --commit <SHA>` and verify all five remote CI jobs. No 9C.3 commit or push has occurred at this recorded checkpoint.

| Verification gate | Prior result | Invalidated by recovery edits? | Remaining action |
|---|---|---|---|
| Live PostgreSQL/browser acceptance | PASS | Expanded snapshot and screenshot only | PASS: session `14524`; evidence reviewed. |
| Workspace tests / typecheck / builds | PASS: 341 tests, 6/6 typechecks and builds | No production or test changes | Reuse. |
| OpenAPI and backend targeted suites | PASS: OpenAPI drift check and 115/115 targeted tests | No backend or contract changes | Reuse. |
| Peer and high-severity audit | PASS: no peer issues; no high/critical advisories | No dependency changes | Reuse. |
| Formatting / lint / diff check | PASS before recovery | Live scripts and evidence changed | PASS: workspace formatting, targeted script lint and diff check rerun. |

| ID | Status | Evidence |
|---|---|---|
| C42 | PASS | Authorized list/detail dialog, Vitest and live manager/fulfilment sessions. |
| C43 | PASS | Live dialog displays current on-hand, reserved, allocated and available. |
| C44 | PASS | Live `RESTOCK +3` and Loomcraft `+1`. |
| C45 | PASS | Live `COUNT_CORRECTION -1`. |
| C46 | PASS | Exact signed 32-bit integer parser tests. |
| C47 | PASS | Decimal, exponent, unsafe and 32-bit overflow rejection tests. |
| C48 | PASS | Reason selector and details required; UI tests. |
| C49 | PASS | Zero delta rejected by validation test. |
| C50 | PASS | Disposable PostgreSQL balance changed and reconciled. |
| C51 | PASS | One immutable movement per successful operation. |
| C52 | PASS | Two successful concurrent adjustments created two audit entries. |
| C53 | PASS | Real reservation and real `409 STOCK_UNAVAILABLE`. |
| C54 | PASS | Conflict feedback preserves input and offers refresh. |
| C55 | PASS | Rejected operation left the complete before snapshot unchanged. |
| C56 | PASS | Rejected operation added no movement or adjustment. |
| C57 | PASS | Two independent sessions' signed deltas reconciled exactly under backend locking. |
| C58 | PASS | The supported signed-delta, operation-key and PostgreSQL row-locking contract was verified by the two-session run. A stale-version `If-Match` / `412` requirement is not applicable. |
| C59 | PASS | Pending submission guarded synchronously; double-click test. |
| C60 | PASS | Real committed response dropped; uncertain UI, refreshed history and no automatic repeat. |
| C61 | PASS | Tenant-prefixed inventory invalidation; unrelated tenant cache preserved in test. |
| C62 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | No inventory-read-only permission exists: both read permissions authorize at least a scoped adjustment. FULFILMENT is restricted to on-hand damage write-off; CATALOG/FINANCE have no inventory read access. |
| C63 | PASS | Direct FULFILMENT restock rejected `403`; backend RBAC suite covers roles and revocation. |
| C64 | PASS | Cross-tenant mutation rejected `404`. |
| C65 | PASS | Delayed successful mutation is fenced after workspace switch in Vitest. |
| C66 | PASS | Two tenant axe checks, eight viewport widths, focus trap and restoration. |
| C67 | PASS | Persistent before/after snapshots match; no persistent inventory mutation. |

Remaining gates preserved: `G80 MANUAL_NVDA_PENDING`, real Razorpay, Shiprocket and notification sender verification, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST and DPDP reviews, production infrastructure/KMS, existing moderate/low npm advisories, field Core Web Vitals, Razorpay iframe accessibility and guest lost-response recovery. Phase 9C.4–9C.6 and 9D have not started.
