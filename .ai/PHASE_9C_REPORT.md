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

## 9C.3 — Complete (`a5af819` / CI `51734814178` `5/5` Passed)

- Focused contract review: `POST /merchant/inventory/adjustments` accepts a signed 32-bit `quantityDelta`, required `reasonCode`, required nonblank `reason` (maximum 300 characters) and required client operation key (maximum 128). It has no `If-Match` or expected-version request field. PostgreSQL row locking serializes deltas; identical operation keys replay, and changed payloads conflict. Commitment-floor failures use HTTP `409 STOCK_UNAVAILABLE`; invalid negative balances or arithmetic overflow use `422 VALIDATION_FAILED`.
- `RESTOCK` and `COUNT_CORRECTION` require `INVENTORY_MANAGE`; `DAMAGE_WRITE_OFF` requires `INVENTORY_FULFILMENT_ADJUST`. Only on-hand adjustments are in scope for the UI; quarantine operations remain outside 9C.3. FULFILMENT receives the scoped adjustment permission; CATALOG and FINANCE do not have inventory access; OWNER and MANAGER have inventory management. Extra grants are restricted to three non-inventory permissions for MANAGER.
- Implemented shared dialog on list/detail, signed integer and reason validation, tenant-scoped invalidation, scoped permissions, 409 recovery, duplicate-submit guard and uncertain-outcome handling. Focused inventory Vitest run passed 16/16 tests; merchant typecheck, feature lint and production build passed.
- `LIVE_9C3_INVENTORY_ADJUSTMENTS_OK` passed against a disposable PostgreSQL clone and separate Redis. A reservation was created through the explicitly invoked test-only `Live9c3ReservationFixture` domain workflow; reducing below commitments returned `409 STOCK_UNAVAILABLE` and left balances, movements, orders, payments and shipments unchanged. Concurrent `+3` and `-1` from two independent sessions reconciled to `+2`, exactly two ledger movements and two audit records. A simulated lost response after a committed `+1` produced exactly one request and one new movement; the UI reported uncertainty and disabled resubmission. Fulfilment restock was `403`, cross-tenant mutation `404`, and a Loomcraft adjustment succeeded without changing Kitroom.
- Dialog axe checks: 0 violations in each tenant; 8 viewport widths had no document overflow, keyboard focus remained trapped and restored on Escape, and no unexpected page or console errors occurred. Kitroom, conflict, mobile and Loomcraft screenshots were inspected.
- `pnpm test`: **341/341 tests across 73 files** (83/83 merchant across 15 files; 237/237 storefront across 54 files). One heavily contended run timed out in existing/new UI tests; a subsequent run found a test fixture initialized before the workspace cache purge. The fixture was corrected and the full suite passed. `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (6/6), `pnpm lint`, `pnpm build` (6/6), `pnpm audit --audit-level=high` (0 high/critical, 1 moderate, 1 low), and `pnpm openapi:check` passed. Backend Spotless/Checkstyle passed; targeted adjustment, concurrency and role-matrix tests passed **115/115** across 3 suites. No backend production or schema changes; no full local backend regression was repeated.
- Latest persistent snapshots match: tenants 2, published products 9, orders 0, carts 31, shoppers 4, merchant users 0, memberships 0, 13 stock rows, on-hand 135, reserved/allocated/quarantine 0, stock-version sum 13, reservation groups/lines/allocated lines 0, 13 movements, 0 adjustments, 83 audit rows, `V061`, 61 successful and 0 failed migrations, 80 FORCE RLS tables. Disposable containers were removed; persistent Redis, MinIO and existing backups were not modified. Database upgrade: `NOT_APPLICABLE — FRONTEND INTEGRATION ONLY`.
- **Final 9C.3 Closure Evidence:** Committed as `a5af819` (`feat(merchant-dashboard): implement phase 9c3 inventory stock adjustment workflows`), pushed to `origin/main`, and remotely verified via GitHub Actions run `51734814178` (**5/5 jobs passed**: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`).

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

## 9C.4 — Complete (`2fd963f` / CI `51740834525` `5/5` Passed)

- **Backend Contract & State Audit:** Inspected `MerchantInventoryController.java`, `InventoryDtos.java`, `InventoryThresholdService.java`, `LowStockAlertPolicy.java`, `LowStockAlertCoordinator.java`, `LowStockOutboxEventHandler.java`, `NotificationEventMappingPolicy.java`, `InventoryItemJdbcRepository.java`, `InventoryBalance.java`, `StockReservationJdbcRepository.java`, and `PermissionPolicy.java`. Confirmed `PATCH /api/v1/merchant/inventory/{inventoryId}/threshold` is supported (requires `If-Match` + `INVENTORY_MANAGE`, validates non-negative `UpdateInventoryThresholdRequest.threshold`, evaluates `LowStockAlertPolicy` inclusive boundary `available <= threshold` and re-arms strictly at `available > threshold`, writes `INVENTORY_THRESHOLD_UPDATED` audit log and emits `inventory.low_stock.v1` outbox event without creating synthetic `stock_movements`). Confirmed `LowStockOutboxEventHandler` acknowledges claims with `notificationDelivery=DEFERRED_TO_PHASE_7D, emailDelivered=false`, `InventoryBalance` calculates `available = onHand - reserved - allocated` without double-subtracting `quarantine`, and individual reservation/allocation lists or manual release endpoints do not exist (`NOT_APPLICABLE_TO_SUPPORTED_CONTRACT`). Zero backend production or schema changes were made.
- **Implementation:**
  - `packages/api-client/src/index.ts`: Re-exported generated `UpdateInventoryThresholdRequest`.
  - `apps/merchant-dashboard/src/features/inventory/api/inventory-api.ts`: Added `updateInventoryThreshold(...)` (`PATCH /merchant/inventory/{inventoryId}/threshold` with `includeTenantHeader: true` and `ifMatchVersion`).
  - `apps/merchant-dashboard/src/features/inventory/validation/inventory-adjustment-validation.ts`: Added `parseThresholdInput` validating `0..2147483647`.
  - `apps/merchant-dashboard/src/features/inventory/inventory-format.ts`: Added `inventoryAvailabilityDetail`, `isCommitmentMovement`, and `isQuarantineMovement`.
  - `apps/merchant-dashboard/src/features/inventory/components/ThresholdUpdateDialog.tsx`: Added `If-Match` dialog with boundary guidance (`Available <= Threshold`), `412 PRECONDITION_FAILED` recovery preserving input + `Reload latest`, `beginPendingMutation` / `captureRequestScope` / `isScopeCurrent` fencing, and tenant-scoped `inventory()` invalidation.
  - `apps/merchant-dashboard/src/features/inventory/pages/InventoryDetailPage.tsx`: Integrated `ThresholdUpdateDialog` (`INVENTORY_MANAGE`-gated `Edit threshold`), low-stock alert episode status (`lowStockAlertActive` + deferred email disclosure), sanitized `returnSearch` filter preservation to `/inventory`, and `Commitments & quarantine visibility` `SurfaceCard`.
  - `apps/merchant-dashboard/src/features/inventory/pages/InventoryPage.tsx`: Synchronized `lowStock`, `limit`, and `variantId` query params via `useSearchParams`, passed `inventoryReturnSearch` state to detail links, added explicit `Low stock` vs `Out of stock` (`0` sellable) captions, and added `cursorStack.length > 1` empty-page recovery (`Reset to first page`).
  - Tests: Added `apps/merchant-dashboard/src/__tests__/inventory-monitoring-9c4.test.tsx` (`3` suites), stabilized parallel cold `React.lazy` query timeout (`5000ms`) in `inventory-list-9c1.test.tsx`, and added `apps/merchant-dashboard/e2e/verify-9c4.mjs`.
- **Verification Evidence (`task-5998` & `task-6013`):**
  - `pnpm -r peers check`: `0` issues.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors/warnings.
  - `pnpm test`: **`344/344` across `74` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 86/16`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js` `594.68 kB` / `182.16 kB` gzip, `index.css` `39.57 kB` / `8.14 kB` gzip, `InventoryDetailPage` `15.53 kB` / `5.09 kB` gzip, `InventoryPage` `9.60 kB` / `3.47 kB` gzip, `inventory-format` `9.41 kB` / `3.76 kB` gzip, `DataTable` `11.04 kB` / `4.19 kB` gzip).
  - `pnpm audit --audit-level=high`: Passed (`0` high/critical; `1 low | 1 moderate` existing).
  - `git diff --check`: Passed.
  - Live `verify-9c4.mjs` (`LIVE_9C4_INVENTORY_MONITORING_OK`, evidence in `docs/evidence/phase-9c/9c4-monitoring-verification.json`):
    - Target `KR-PTKD-40L`: after quarantine + reservation `{onHand:5, reserved:2, allocated:0, quarantine:1, available:3, threshold:2, lowStockAlertActive:false, version:3, movements:3, lowStockOutbox:0, thresholdAudits:0}`; after threshold update via UI `{onHand:5, reserved:2, allocated:0, quarantine:1, available:3, threshold:3, lowStockAlertActive:true, version:4, movements:3, lowStockOutbox:1, thresholdAudits:1}`.
    - Security & workflow checks: `staleIfMatchStatus=412`, `crossTenantThresholdStatus=404`, `fulfilmentThresholdStatus=403`, `restockLeftLowStockFilter=true`.
    - Accessibility & layout: `8/8` responsive viewports (`320..1920`, `0` overflow), `axe-core` `0` critical/serious (`0` total) on list and detail pages, `[]` console/page errors, `4` visually inspected screenshots (`9c4-low-stock-monitoring.png`, `9c4-quarantine-history.png`, `9c4-stock-commitments.png`, `9c4-monitoring-mobile.png`).
    - Persistent Postgres unchanged: `V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `stockRows=13`, `onHand=135`, `orders=0`, `users=0`, `memberships=0`.

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| C68 | PASS | `?lowStock=true` URL-synced toggle displays low-stock & zero-stock items cleanly in `InventoryPage` and `verify-9c4.mjs`. |
| C69 | PASS | `available <= threshold` boundary verified (`3 <= 3` activates `lowStockAlertActive`, `lowStockOutbox=1`), zero-stock (`available=0, threshold=0`) shows `Unavailable` + `Out of stock`. |
| C70 | PASS | Restocking above threshold removes item from `?lowStock=true` (`restockLeftLowStockFilter=true`), resetting `lowStockAlertActive=false`. |
| C71 | PASS | `ThresholdUpdateDialog` enforces non-negative 32-bit integers (`0..2147483647`) and shows boundary hint. |
| C72 | PASS | `ThresholdUpdateDialog` sends `If-Match` version, handles `412 PRECONDITION_FAILED` preserving input + `Reload latest`, zero synthetic movements created (`movements: 3 -> 3`). |
| C73 | PASS | `INVENTORY_THRESHOLD_UPDATED` audit log and `inventory.low_stock.v1` outbox event verified in DB (`thresholdAudits=1, lowStockOutbox=1`); `fulfilmentThresholdStatus=403`, `crossTenantThresholdStatus=404`. |
| C74 | PASS | Low-stock episode status (`lowStockAlertActive`) shown honestly with explicit note that external email notification delivery is deferred (`emailDelivered=false`). |
| C75 | PASS | `InventoryDetailPage` renders explicit commitment equation `On hand - Reserved - Allocated = Available` with live values (`5 - 2 - 0 = 3`). |
| C76 | PASS | `InventoryDetailPage` preserves filter context (`returnSearch`) safely back to `/inventory?lowStock=true...` and `InventoryPage` handles empty page 2 (`Reset to first page`). |
| C77 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend does not expose per-order reservation record listings or manual reservation release APIs; `Reservation Hold` / `Reservation Release` movements surface in history without unsupported release actions. |
| C78 | PASS | `quarantine` metric (`1`) and `Quarantine Move` movement ledger entries visible without double-subtracting `quarantine` from `available`. |
| C79 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend has no allocated-list or fulfilment-pick release endpoint (`9D`); allocation bucket (`allocated=0`) and allocation movements surface cleanly. |
| C80 | PASS | Recent commitment & quarantine movements render cleanly using `${formatMovementType(m.type)} (${m.referenceType || "Ledger"})` without colliding with table cell queries. |
| C81 | PASS | Workspace switching fences pending threshold mutations (`beginPendingMutation` / `captureRequestScope` / `isScopeCurrent`) and clears stale cross-tenant query keys. |
| C82 | PASS | `FULFILMENT` role sees no `Edit threshold` CTA (`FULFILMENT` excludes `INVENTORY_MANAGE`) and direct API threshold update returns `403`. |
| C83 | PASS | Multi-tenant threshold isolation verified (`crossTenantThresholdStatus=404`) and persistent Postgres (`stockRows=13`, `onHand=135`, `orders=0`) untouched. |
| C84 | PASS | Cold-lazy route Vitest stabilization (`5000ms`), `inventory-monitoring-9c4.test.tsx` (`3` suites), and `344/344` workspace tests passed. |
| C85 | PASS | `8/8` responsive viewports (`320..1920`) passed with zero horizontal overflow (`9c4-monitoring-mobile.png` inspected). |
| C86 | PASS | `axe-core` audit passed with `0` critical/serious (`0` total) violations across low-stock list and commitment/quarantine detail states. |

- **Final 9C.4 Closure Evidence:** Committed as `2fd963f` (`feat(merchant-dashboard): implement phase 9c4 low stock monitoring and inventory commitment visibility`), pushed to `origin/main`, and remotely verified via GitHub Actions run `51740834525` (**5/5 jobs passed**: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`).

## 9C.5 — Complete (`56b14a1` / CI `51747599830` `5/5` Passed)

- **Scope & Hardening Summary:** Audited and hardened inventory-wide RBAC across all five merchant roles, cross-tenant workspace-switch route sanitization, catalog-to-inventory operational integration, error/uncertainty recovery, keyboard dialog focus, and responsive security. Zero backend Java or Flyway schema modifications were required.
- **Role Permission Matrix (Verified Against Live Backend `PermissionPolicy` & UI Guards):**
  - `OWNER` & `MANAGER`: Full `/inventory` and `/inventory/:id` access, all four adjustment reasons (`RESTOCK`, `COUNT_CORRECTION`, `DAMAGE_WRITE_OFF`, `QUARANTINE_MOVE`), threshold edits (`If-Match` `PATCH /threshold`), and `CATALOG_READ`/`CATALOG_WRITE` bi-directional variant <-> inventory links.
  - `FULFILMENT`: Sees `Inventory` nav, `/inventory`, `/inventory/:id`, `View product` link, and `Inventory` link on catalog variant rows; `Adjust stock` strictly scoped to `DAMAGE_WRITE_OFF` only; `Edit threshold` hidden (`INVENTORY_MANAGE` absent); direct `RESTOCK` & `PATCH /threshold` return `403`.
  - `CATALOG`: `Inventory` nav hidden; direct `/inventory` & `/inventory/:id` render `"Permission required"` without issuing API requests; catalog variant rows show `Edit` and hide `Inventory` link; direct API `GET/POST/PATCH` across `/merchant/inventory/**` return `403`.
  - `FINANCE` & Non-Inventory Extra Grants (`REFUND_INITIATE`, `FINANCE_EXPORT`, `THEME_PUBLISH`): `Inventory` nav hidden; `/inventory` blocked (`"Permission required"`); direct API `/merchant/inventory/**` return `403` (DB constraint `chk_memberships_extra_role` restricts extra grants to `MANAGER`). No fabricated read-only inventory permission exists in the backend (`NOT_APPLICABLE_TO_SUPPORTED_CONTRACT`).
- **Implementation:**
  - `apps/merchant-dashboard/src/features/workspace/workspace-routing.ts`: Extended `resolveSafeWorkspaceRoute` to strip `variantId`, `locationId`, and `productId` alongside `cursor`, `after`, and `before`.
  - `apps/merchant-dashboard/src/features/workspace/WorkspaceProvider.tsx`: Sanitizes prior-tenant routes/params (`shouldSanitizeDuringSwitch`) immediately on `"switching"` during cross-tenant transitions and `"access_revoked"` recovery before mounting target-tenant views, eliminating 1-frame stale parameter fetches while preserving initial deep-link selection flows.
  - `apps/merchant-dashboard/src/features/catalog/components/ProductVariantsSection.tsx`: Added `<PermissionGate anyOf={["INVENTORY_MANAGE", "INVENTORY_FULFILMENT_ADJUST"]}>` `Inventory` link (`/inventory?variantId=...`) for active and archived variants (with responsive `inline-flex flex-wrap` row actions).
  - Tests: Added `apps/merchant-dashboard/src/__tests__/inventory-integration-9c5.test.tsx` (`4` test blocks covering RBAC matrix, Catalog `<->` Inventory active/archived links, workspace-switch query sanitization, `403 MEMBERSHIP_REQUIRED` revocation, `401` session expiry, and `429` + `503` uncertain adjustment recovery), stabilized parallel cold-route timing (`15000ms` / `5000ms`) in `customization-editor-9b3.test.tsx` & `inventory-monitoring-9c4.test.tsx`, and added `apps/merchant-dashboard/e2e/verify-9c5.mjs` (also exporting shared disposable stack helpers).
- **Consolidated Verification (`task-6347` & `task-6352`):**
  - `pnpm format:check`: Passed (`All matched files use Prettier code style!`).
  - `pnpm -r peers check`: Passed (`0` issues).
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors/warnings.
  - `pnpm test`: **`348/348` across `75` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 90/17`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 594.93 kB` / `182.22 kB` gzip, `index.css 39.57 kB` / `8.14 kB` gzip, `ProductEditorPage 114.68 kB` / `29.51 kB` gzip, `InventoryDetailPage 15.53 kB` / `5.09 kB` gzip, `InventoryPage 9.60 kB` / `3.47 kB` gzip).
  - `pnpm audit --audit-level=high`: Passed (`0` high/critical; `1 low | 1 moderate` existing).
  - `git diff --check`: Passed.
  - Live `verify-9c5.mjs` (`LIVE_9C5_INVENTORY_INTEGRATION_SECURITY_OK`, `docs/evidence/phase-9c/9c5-integration-security-verification.json`): Verified all 5 roles against live backend, `catalogApiStatus={list:403,detail:403,adjust:403,threshold:403}`, `financeApiStatus={list:403,threshold:403}`, `fulfilmentApiStatus={restock:403,threshold:403}`, shared SKU `KR-PTKD-40L` multi-tenant isolation & workspace switch URL sanitization, archived variant `Inventory` link, keyboard `Escape` dialog dismissal, `8/8` responsive viewports (`320..1920`, `0` overflow), `axe-core` `0` violations, revoked Loomcraft membership (`Workspace access removed`), `401` session expiry redirect (`Sign in` / `Session expired`), `3` visually inspected PNG captures (`9c5-inventory-catalog-integration.png`, `9c5-inventory-permissions.png`, `9c5-inventory-mobile.png`), zero console/page errors, and persistent PG unchanged (`V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `stockRows=13`, `onHand=135`, `orders=0`, `users=0`, `memberships=0`).

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| C87 | PASS | Live & unit RBAC verified across `OWNER`, `MANAGER`, `FULFILMENT`, `CATALOG`, `FINANCE`. |
| C88 | PASS | `FULFILMENT` scoped strictly to `DAMAGE_WRITE_OFF` in UI and rejected `403` on `RESTOCK` & `PATCH /threshold`. |
| C89 | PASS | `CATALOG` sidebar hides `Inventory`, routes show `Permission required`, variant row hides `Inventory` link, API calls return `403`. |
| C90 | PASS | `FINANCE` sidebar hides `Inventory`, routes block `/inventory`, direct API calls return `403`. |
| C91 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend defines only `INVENTORY_MANAGE` & `INVENTORY_FULFILMENT_ADJUST` (`PermissionPolicy.java`) and restricts `extra_permissions` to `MANAGER`; no read-only inventory role/permission is invented. |
| C92 | PASS | `MANAGER` vs `OWNER` & `extra_permissions` (`REFUND_INITIATE`, `FINANCE_EXPORT`, `THEME_PUBLISH`) verified via unit tests and live backend RBAC checks. |
| C93 | PASS | Direct URL navigation to `/inventory` & `/inventory/:id` renders `AccessDeniedState` (`Permission required`) without issuing inventory API fetches. |
| C94 | PASS | Unauthorized direct HTTP `GET/POST/PATCH` calls on `/merchant/inventory/**` rejected with HTTP `403` across `CATALOG`, `FINANCE`, and disallowed `FULFILMENT` writes. |
| C95 | PASS | Same-SKU (`KR-PTKD-40L`) Kitroom vs Loomcraft isolation verified in live browser & unit tests with strict `X-Tenant-Id` and zero Kitroom leakage. |
| C96 | PASS | `resolveSafeWorkspaceRoute` & `WorkspaceProvider` strip `variantId`, `locationId`, `productId`, `cursor`, `after`, `before` before target tenant mounts. |
| C97 | PASS | Tenant-scoped `merchantQueryKeys.tenant(id).inventory*` caches purged cleanly across workspace switches (`purgeTenantCaches`) and `isScopeCurrent` fencing. |
| C98 | PASS | Concurrent `access_revoked` (`403 MEMBERSHIP_REQUIRED`) clears active tenant, purges inventory rows, and transitions to `Workspace access removed`. |
| C99 | PASS | Session expiry (`401 UNAUTHENTICATED`) triggers single-flight session check, purges client caches, and redirects to `/auth/login?...&reason=expired`. |
| C100 | PASS | `StockAdjustmentDialog` handles `429 RATE_LIMITED` (`retry-after`), `503` uncertain timeout (warning banner + disabled blind resubmit), and `409` conflicts cleanly. |
| C101 | PASS | Catalog Variant row links to `/inventory?variantId=...` with permission-gated `Inventory` CTA (`OWNER`/`MANAGER`/`FULFILMENT`). |
| C102 | PASS | `InventoryDetailPage` `View product` navigates cleanly to active catalog editor and archived product variants preserve read-only `Inventory` inspection link. |
| C103 | PASS | Filtered inventory alert (`Filtered to a specific SKU variant`) includes `Show all variants` recovery back to unfiltered list. |
| C104 | PASS | Live keyboard `Escape` dialog dismissal & focus management plus button/input accessibility labels verified (`0` axe violations). |
| C105 | PASS | `8/8` responsive viewports (`320..1920`) passed with zero horizontal overflow (`9c5-inventory-mobile.png` inspected). |
| C106 | PASS | `axe-core` WCAG 2.0/2.1/2.2 A/AA scan reported `0` violations across catalog-filtered inventory states. |
| C107 | PASS | Workspace Vitest (`348/348` across `75` files; `90/17` merchant), TypeScript (`6/6`), ESLint (`0`), Prettier, peers, and builds (`6/6`) all passed. |
| C108 | PASS | Zero `localStorage`/`sessionStorage` persistence of tenant IDs, auth tokens, or inventory authority (`verify-9c5.mjs` & `inventory-integration-9c5.test.tsx`). |
| C109 | PASS | Persistent Compose PostgreSQL verified untouched before/after (`V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `stockRows=13`, `onHand=135`, `orders=0`). |

- **Final 9C.5 Closure Evidence:** Committed as `56b14a1` (`feat(merchant-dashboard): implement phase 9c5 inventory security and operational integration`), pushed to `origin/main`, and remotely verified via GitHub Actions run `51747599830` (**5/5 jobs passed**: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`).

## 9C.6 — Complete Phase 9C Inventory Closure & Reconciliation

- **Cross-Checkpoint Closure Inventory (`9C.1`–`9C.5`):**
  - `9C.1` (`bb56c4c` + `0ded914` / CI `51558630118` `5/5` Passed): Protected `/inventory` list, cursor pagination, tenant-scoped keys, `C01`–`C20`.
  - `9C.2` (`41b921f` / CI `51612176368` `5/5` Passed): `/inventory/:id` balance cards, immutable movement history ledger, `C21`–`C41` (`LIVE_9C2_INVENTORY_HISTORY_OK`).
  - `9C.3` (`a5af819` / CI `51734814178` `5/5` Passed): `StockAdjustmentDialog` signed deltas, `operationKey` locking, `409 STOCK_UNAVAILABLE`, lost-response uncertainty, `C42`–`C67` (`LIVE_9C3_INVENTORY_ADJUSTMENTS_OK`).
  - `9C.4` (`2fd963f` / CI `51740834525` `5/5` Passed): `?lowStock=true` URL monitoring, `If-Match` `ThresholdUpdateDialog`, `412` recovery, commitments & quarantine visibility, `C68`–`C86` (`LIVE_9C4_INVENTORY_MONITORING_OK`).
  - `9C.5` (`56b14a1` / CI `51747599830` `5/5` Passed): 5-role RBAC matrix, `WorkspaceProvider` cross-tenant route sanitization + `variantId`/`locationId`/`productId` stripping, `Catalog <-> Inventory` bi-directional integration, `429`/uncertainty/revocation/session expiry recovery, `C87`–`C109` (`LIVE_9C5_INVENTORY_INTEGRATION_SECURITY_OK`).
- **Targeted Backend, Contract & Consolidated Workspace Verification (`task-6387`, `task-6393`, `task-6397`):**
  - **Targeted Backend Inventory Regression (`8` Surefire suites): `63/63` passed** (`0` failures, `0` errors, `0` skipped — `InventoryAdjustmentAndAlertDomainUnitTests 4/4`, `InventoryAdjustmentAndAlertIntegrationTest 6/6`, `InventoryAdjustmentConcurrencyIntegrationTest 2/2`, `InventoryDomainUnitTests 33/33`, `InventoryLedgerAndConcurrencyIntegrationTest 3/3`, `ReservationDomainUnitTests 5/5`, `StockReservationConcurrencyAndIsolationIntegrationTest 5/5`, `StockReservationLifecycleAndWorkerIntegrationTest 5/5`). Full backend suite remains unchanged (`689/689` across `128` Surefire suites in CI run `51747599830`, zero Java or Flyway changes across `9C.1`–`9C.6`).
  - **OpenAPI Contract & Client Sync:** `pnpm openapi:check` passed (`OpenApiContractSyncTest` `1/1`, zero drift).
  - **Workspace Vitest:** **`348/348` across `75` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 90/17`, `storefront 237/54`).
  - **Workspace Quality & Security Gates:** `pnpm format:check` (`0` errors), `pnpm -r peers check` (`0` issues), `pnpm typecheck` (`6/6`), `pnpm lint` (`0` errors/warnings), `pnpm build` (`6/6`; merchant `index.js 594.93 kB` / `182.22 kB` gzip, `index.css 39.57 kB` / `8.14 kB` gzip, `ProductEditorPage 114.68 kB` / `29.51 kB` gzip, `InventoryDetailPage 15.53 kB` / `5.09 kB` gzip, `InventoryPage 9.60 kB` / `3.47 kB` gzip), `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate` existing), `git diff --check` (`0` issues).
  - **Live Closure Acceptance (`apps/merchant-dashboard/e2e/verify-9c6.mjs` -> `LIVE_9C6_INVENTORY_CLOSURE_OK`, `docs/evidence/phase-9c/9c6-closure-verification.json`):**
    - `Live9c3ReservationFixture` seeded live backend cart reservation (`beforeWorkflow`: `onHand=6, reserved=2, allocated=0, quarantine=0, available=4, threshold=2`).
    - UI `RESTOCK +4` (`afterRestock`: `onHand=10, available=8, version=3, movements=3, adjustments=1, movementDeltaSum=10`); UI boundary `Edit threshold` (`afterThreshold`: `threshold=8, lowStockAlertActive=true, movements=3`); UI `FULFILMENT` `DAMAGE_WRITE_OFF -1` (`afterAll`: `onHand=9, available=7, version=5, movements=4, adjustments=2, movementDeltaSum=9`).
    - Enforced `409 STOCK_UNAVAILABLE` commitment floor (`overReserveStatus=409`), `404` cross-tenant read (`crossTenantStatus=404`), `403` `FULFILMENT` restock/threshold (`{restock:403, threshold:403}`), `403` `CATALOG` list (`catalogForbiddenStatus=403`), and `WorkspaceSwitcher` Loomcraft isolation.
    - Verified global DB ledger invariants (`invalidBalances=0, ledgerMismatches=0, quarantineMismatches=0`), `webStorageLen=0`, `8/8` responsive viewports (`320..1920`, `0` overflow), `axe-core` `0` critical/serious on both list & detail views, `2` inspected screenshots (`9c6-inventory-closure-desktop.png`, `9c6-inventory-closure-mobile.png`), untouched external backups (`1,001,642` & `537,525` bytes), and untouched persistent Compose PG (`V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `stockRows=13`, `onHand=135`, `orders=0`, `users=0`, `memberships=0`).

### Acceptance Criteria C110–C125 & Full Inventory Ledger Closure

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| C110 | PASS | End-to-end `Catalog -> Inventory?variantId -> Detail -> Restock -> Threshold -> Low-Stock -> Damage Write-Off` reconciles `onHand === movementDeltaSum` (`9 === 9`) in `verify-9c6.mjs`. |
| C111 | PASS | Concurrent adjustments, row locking, and `409 STOCK_UNAVAILABLE` commitment floor verified across `63/63` targeted backend inventory tests and `verify-9c6.mjs`. |
| C112 | PASS | `ThresholdUpdateDialog` preserves `If-Match` concurrency without creating synthetic ledger movements (`movements: 3 -> 3`). |
| C113 | PASS | `inventory_items` vs `stock_movements` global DB SQL parity verified zero negative balances and zero `delta_on_hand` / `delta_quarantine` drift. |
| C114 | PASS | Full `8`-suite backend inventory unit/integration/concurrency regression passed (`63/63`) against Testcontainers PostgreSQL + Redis. |
| C115 | PASS | OpenAPI specification & `@commerceos/api-client` TypeScript SDK confirmed synchronized (`pnpm openapi:check`, `OpenApiContractSyncTest 1/1`). |
| C116 | PASS | Full workspace Vitest regression passed (`348/348` across `75` files; `90/17` merchant-dashboard) post-final-edit. |
| C117 | PASS | Workspace Prettier, peer compatibility, TypeScript (`6/6`), ESLint (`0`), and production Vite/Next builds (`6/6`) all passed. |
| C118 | PASS | Full 5-role security matrix (`OWNER`, `MANAGER`, `FULFILMENT`, `CATALOG`, `FINANCE`) & cross-tenant isolation re-verified without regressions. |
| C119 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend retains zero read-only inventory permission and zero per-reservation/allocation listing or release controls (documented transparently in UI & reports). |
| C120 | PASS | `8/8` responsive viewports (`320..1920`) passed with zero overflow; `9c6-inventory-closure-desktop.png` & `9c6-inventory-closure-mobile.png` visually verified. |
| C121 | PASS | `axe-core` WCAG 2.0/2.1/2.2 A/AA audits reported zero critical/serious violations across desktop & mobile closure states. |
| C122 | PASS | `webStorageLen === 0` confirmed zero tenant/token/balance leakage into `localStorage` or `sessionStorage`. |
| C123 | PASS | `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate`) and `git diff --check` passed. |
| C124 | PASS | Persistent Compose PostgreSQL remained completely untouched (`V061`, `61/61` migrations, `80` `FORCE RLS`, `stockRows=13`, `onHand=135`, `orders=0`). |
| C125 | PASS | External pre-upgrade backups (`commerceos-pre-7d6-v055-20261216.sql` `1,001,642` bytes & `commerceos-pre-7e6-v059-20261217.sql` `537,525` bytes) verified intact; all disposable containers cleaned up. |

### Phase 9C Golden Journeys A–P

| Journey | Scenario | Outcome | Evidence |
|---|---|---|---|
| A | Authenticated inventory manager views paginated Kitroom balances | PASS | `9C.1` (`159` -> `C01–C20`) + `verify-9c6.mjs` |
| B | Product search, SKU/title filtering & empty-state filter recovery | PASS | `9C.1` & `inventory-list-9c1.test.tsx` + `9c4` page-2 recovery |
| C | Keyset cursor forward/backward navigation & page-size resets | PASS | `9C.1` (`verify-9c1.mjs` / `inventory-list-9c1.test.tsx`) + `inventory-monitoring-9c4.test.tsx` |
| D | Inventory detail card inspection & authoritative server balance math | PASS | `9C.2` (`LIVE_9C2_INVENTORY_HISTORY_OK`) + `9c6-inventory-closure-desktop.png` |
| E | Immutable movement ledger inspection & unknown/empty fallback | PASS | `9C.2` (`inventory-detail-9c2.test.tsx` & `verify-9c2.mjs`) |
| F | Positive restock & signed integer validation (`StockAdjustmentDialog`) | PASS | `9C.3` (`LIVE_9C3_INVENTORY_ADJUSTMENTS_OK`) + `verify-9c6.mjs` (`RESTOCK +4`) |
| G | Count correction & duplicate-submit idempotent operation key safety | PASS | `9C.3` (`inventory-adjustment-9c3.test.tsx` & `verify-9c3.mjs`) |
| H | Commitment floor enforcement (`409 STOCK_UNAVAILABLE`) | PASS | `9C.3` + `verify-9c6.mjs` (`overReserveStatus=409`) |
| I | Lost-response network uncertainty recovery & `429` handling | PASS | `9C.3` + `inventory-integration-9c5.test.tsx` |
| J | Low-stock URL filtering (`?lowStock=true`) & zero-stock boundary | PASS | `9C.4` (`LIVE_9C4_INVENTORY_MONITORING_OK`) + `9c6-inventory-closure-mobile.png` |
| K | `If-Match` threshold update, `412` conflict reload & `inventory.low_stock.v1` | PASS | `9C.4` + `verify-9c6.mjs` (`threshold=8, lowStockAlertActive=true`) |
| L | Aggregate commitments & quarantine isolation visibility without double subtraction | PASS | `9C.4` (`9c4-quarantine-history.png`, `9c4-stock-commitments.png`) |
| M | Full 5-role RBAC enforcement & `FULFILMENT` action scoping | PASS | `9C.5` (`LIVE_9C5_INVENTORY_INTEGRATION_SECURITY_OK`) + `verify-9c6.mjs` |
| N | Catalog Variant `<->` Inventory bi-directional navigation (active & archived) | PASS | `9C.5` (`9c5-inventory-catalog-integration.png`) + `verify-9c6.mjs` |
| O | Multi-tenant same-SKU isolation, workspace switch URL sanitization & revocation/session expiry | PASS | `9C.5` (`WorkspaceProvider.tsx` + `verify-9c5.mjs`) + `verify-9c6.mjs` |
| P | Responsive layout (`320..1920`), WCAG A/AA axe (`0` violations), DB & ledger closure | PASS | `9C.6` (`LIVE_9C6_INVENTORY_CLOSURE_OK` + `63/63` backend + `348/348` Vitest) |

### Honest Contract Boundaries & Preserved Open Gates

- **Honest Contract Boundaries:** (1) Stock adjustments use signed deltas, `operationKey`, and PostgreSQL row locking rather than `If-Match` (`C58`); (2) Threshold updates use `If-Match` optimistic locking and produce zero synthetic stock movements (`C72`); (3) No purely read-only inventory permission exists in backend `PermissionPolicy` and extra grants are constrained to `MANAGER` via `chk_memberships_extra_role` (`C62`, `C91`); (4) Backend exposes aggregate `reserved`/`allocated`/`quarantine` counters and movement history entries rather than per-order reservation/allocation lists or manual release actions (`C77`, `C79`); (5) `LowStockOutboxEventHandler` marks outbox claims `DEFERRED_TO_PHASE_7D` (`emailDelivered=false`), honestly disclosed in `InventoryDetailPage` (`C74`).
- **Remaining Open Gates Preserved:** `G80 MANUAL_NVDA_PENDING`, real Razorpay TEST credentials (`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`), real Shiprocket verification (`REAL_SHIPROCKET_VERIFICATION_PENDING`), real external notification sender verification (`REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`), `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP statutory legal reviews, production KMS/infrastructure, `1 low | 1 moderate` transitive npm advisories, field Core Web Vitals, Razorpay iframe accessibility, and guest lost-response recovery.
- **Closure Status:** **PHASE 9C COMPLETE — ENGINEERING VERIFIED & CI-VERIFIED (`a1c8c04` / CI `51751970418` `5/5` Passed).** Phase **9D.1** commenced subsequently; see [PHASE_9D_REPORT.md](./PHASE_9D_REPORT.md).
