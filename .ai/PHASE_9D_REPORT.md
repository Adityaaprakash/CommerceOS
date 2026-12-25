# CommerceOS — Phase 9D Report (Merchant Orders, Manual Fulfilment & Invoicing)

Last updated: 2026-12-25 | Baseline entering 9D: **Phase 9C (`9C.1`–`9C.6`) COMPLETE & CI-VERIFIED (`a1c8c04` / CI `51751970418` `5/5` Passed)**

## 9D.1 — Merchant Orders Workspace, Discovery, Filters & Pagination

- **Scope:** Replaced the `/orders` placeholder with the real, tenant-scoped `OrdersPage` backed by `GET /api/v1/merchant/orders`, re-exported generated OpenAPI order summary types in `@commerceos/api-client`, added `workspace-routing.ts` sanitization for `orderId`/`shipmentId`/`invoiceId`/`q`, built independent status/method badge primitives (`OrderStatusBadges.tsx`), and added unit + live disposable E2E verification. Zero backend Java or Flyway changes were required.
- **Files Added / Updated:**
  - `packages/api-client/src/index.ts` (re-exported `MerchantOrderPageResponse`, `MerchantOrderSummaryView`).
  - `apps/merchant-dashboard/src/features/workspace/workspace-routing.ts` (strips `orderId`, `shipmentId`, `invoiceId`, `q` on cross-tenant workspace switch).
  - `apps/merchant-dashboard/src/app/routing/AppRouter.tsx` (lazy-loads `OrdersPage` on `/orders`).
  - `apps/merchant-dashboard/src/features/orders/api/orders-api.ts` (`listOrders`).
  - `apps/merchant-dashboard/src/features/orders/order-format.ts` (status/payment/COD/shipment badge meta with unknown fallback, `Asia/Kolkata` timestamp formatting, `ownershipType` labels for `GUEST`/`ACCOUNT`/`ANONYMIZED`, strict `^[A-Za-z0-9-]+$` max-40 order-number prefix validator, IST date-bound converter).
  - `apps/merchant-dashboard/src/features/orders/components/OrderStatusBadges.tsx`.
  - `apps/merchant-dashboard/src/features/orders/pages/OrdersPage.tsx`.
  - `apps/merchant-dashboard/src/__tests__/foundation-9a1.test.tsx` (updated `/orders` expectation).
  - `apps/merchant-dashboard/src/__tests__/orders-list-9d1.test.tsx` (`3` test suites covering formatting/validation, pagination/filters/debounced search/cursor reset, RBAC `CATALOG` block, API retry recovery, and multi-tenant isolation).
  - `apps/merchant-dashboard/e2e/orders-e2e-helpers.mjs` (reusable HMAC-signed guest storefront checkout helper + disposable PG/Redis/optional-MinIO stack booter) and `apps/merchant-dashboard/e2e/verify-9d1.mjs`.
  - `.ai/PHASE_9C_REPORT.md` & `.ai/CURRENT_STATE.md` (stamped verified `9C.6` commit `a1c8c04` / CI `51751970418` `5/5`).
- **Consolidated Local Verification (`task-6637` / `task-6649`):**
  - `pnpm format:check`: Passed (`All matched files use Prettier code style!`).
  - `pnpm -r peers check`: Passed (`0` peer dependency issues).
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm test`: **`351/351` across `76` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 93/18`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 595.44 kB` / `182.34 kB` gzip, `index.css 40.54 kB` / `8.37 kB` gzip, lazy `OrdersPage 13.77 kB` / `4.77 kB` gzip).
  - `pnpm audit --audit-level=high`: Passed (`0` high/critical; `1 low | 1 moderate` existing transitive advisories).
  - `git diff --check`: Passed.
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9d1.mjs` -> `LIVE_9D1_ORDERS_WORKSPACE_OK`, `docs/evidence/phase-9d/9d1-orders-verification.json`):**
  - Seeded **11 real Kitroom orders** (`10` COD `CONFIRMED` + `1` Prepaid `PENDING_PAYMENT` `ORD-2026-00011`) and **1 real Loomcraft COD order** (`ORD-2026-00001`) via HMAC-signed storefront cart -> quote -> order APIs with zero SQL order/ledger mutation.
  - Verified `CATALOG` nav hidden, `/orders` renders `"Permission required"`, direct `GET /api/v1/merchant/orders` returns `403`.
  - Verified `FINANCE` and `FULFILMENT` read access to `/orders`.
  - Verified `Rows per page = 10` real keyset pagination (`Page 1 (10 loaded)` -> `Next` -> `Page 2 (1 loaded)` -> `Previous` -> `Page 1 (10 loaded)`).
  - Verified `status=PENDING_PAYMENT`, `paymentMethod`, debounced `q` order-number prefix search, IST `from`/`to` date bounds, and `Clear filters`.
  - Verified `WorkspaceSwitcher` transition Kitroom -> Loomcraft stripped `q=` from URL and isolated same-series `ORD-2026-00001` cleanly.
  - Verified `webStorageLen === 0`, `0` console/page errors, `8/8` responsive viewports (`320..1920`, `overflowWidths=[]`), `axe-core` `0` violations across `wcag2a`/`wcag2aa`/`wcag21aa`/`wcag22aa`, and visually inspected `docs/evidence/phase-9d/9d1-orders-desktop.png`, `9d1-orders-mobile.png`, and `9d1-loomcraft-orders.png`.
  - **Honest Shell Advisory Recorded:** Separate `wcag21a` axe check flagged `3` pre-existing `label-content-name-mismatch` (`serious`) nodes strictly in the shared `MerchantSidebar` / `WorkspaceSwitcher` shell (`OrdersPage` content itself had `0` violations).
  - Persistent Compose PostgreSQL untouched before/after (`V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `tenants=2`, `products=9`, `orders=0`, `carts=31`, `shoppers=4`, `users=0`, `memberships=0`, `stockRows=13`, `onHand=135`, `movements=13`, `audit=83`).

### Acceptance Criteria D01–D23

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| D01 | PASS | `/orders` lazy-loaded in `AppRouter.tsx` behind `RequireRoutePermission routeId="orders"`. |
| D02 | PASS | `GET /api/v1/merchant/orders` returns real tenant-scoped `MerchantOrderPageResponse`; zero fabricated rows. |
| D03 | PASS | `OrdersPage` renders authoritative INR integer-paise subtotal, discount, tax, and grand total (`tabular-nums`). |
| D04 | PASS | Commercial order status rendered independently with honest note separating payment capture, COD, and shipments. |
| D05 | PASS | `exceptionFlag` (`Exception`) and `historicalCustomerExcluded` (`Customer anonymized`) badges rendered when true. |
| D06 | PASS | `ownershipType` formats `GUEST`, `ACCOUNT`, and `ANONYMIZED` accurately without leaking PII. |
| D07 | PASS | Timestamps formatted in `Asia/Kolkata` (`Created (IST)` header + full IST tooltip). |
| D08 | PASS | Order-number prefix search (`q`) debounced 300 ms, validated `^[A-Za-z0-9-]+$` max 40 client-side before API call. |
| D09 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend `/merchant/orders` supports order-number prefix search only; no customer name/email search is supported or exposed in URLs. |
| D10 | PASS | `status` filter (`OrderStatus`) URL-synced and verified live (`PENDING_PAYMENT`). |
| D11 | PASS | `paymentMethod` filter (`PREPAID`/`COD`) URL-synced and tested. |
| D12 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend `listMerchantOrders` does not support `paymentStatus`, `codStatus`, or `fulfilmentStatus` server filters or summary list columns; zero N+1 detail fetching added. |
| D13 | PASS | IST `from`/`to` date inputs convert cleanly to exact UTC `Instant` boundaries with inverted-range validation. |
| D14 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend fixes sort order to `created_at DESC, id DESC` with no custom sort or store-wide order count endpoint. |
| D15 | PASS | Keyset cursor pagination (`10`/`20`/`50`/`100`) verified live across 11 Kitroom orders (`Page 1 (10 loaded)` <-> `Page 2 (1 loaded)`). |
| D16 | PASS | Changing filters/limit resets cursor stack to page 1; expired cursor shows `Pagination cursor expired` + `Reset to first page`. |
| D17 | PASS | Empty, filtered-empty (`No matching orders` + `Clear filters`), loading skeleton (`DataTableLoadingRows` valid DOM), and retryable error recovery states implemented and unit-tested. |
| D18 | PASS | `CATALOG` blocked in sidebar, route (`Permission required`), and API (`403`); `FINANCE` & `FULFILMENT` read access verified live. |
| D19 | PASS | Multi-tenant same-order-number (`ORD-2026-00001`) Kitroom/Loomcraft isolation verified live and in unit tests. |
| D20 | PASS | `resolveSafeWorkspaceRoute` strips `q`, `cursor`, `orderId`, `shipmentId`, `invoiceId` on workspace switch; verified live. |
| D21 | PASS | Sanitized `orderReturnSearch` passed via router state to `/orders/:orderId` links (zero customer PII in query strings). |
| D22 | PASS | `8/8` responsive viewports (`320..1920`, zero horizontal overflow), `0` `wcag2a`/`wcag2aa`/`wcag21aa`/`wcag22aa` axe violations (`3` pre-existing `wcag21a` shell advisories disclosed), screenshots inspected. |
| D23 | PASS | `webStorageLen === 0`, `351/351` Vitest, `6/6` builds, `typecheck`/`lint`/`format`/`peers`/`audit`/`git diff --check` passed, persistent PG untouched. |

### Honest Contract Boundaries & Preserved Open Gates

- **Honest Contract Boundaries (9D.1):** `GET /api/v1/merchant/orders` does not return `codFeePaise`, customer name/email, item count, payment status, COD status, or shipment status; does not accept customer PII search, payment/COD/shipment filters, custom sort, or store-wide count requests. Zero N+1 list detail fetching was introduced.
- **Pre-existing Shell Accessibility Advisory:** `wcag21a` (`label-content-name-mismatch`, `3` nodes) flagged strictly on pre-existing shared `MerchantSidebar` / `WorkspaceSwitcher` chrome (`OrdersPage` content `0` violations).
- **Remaining Open Gates Preserved:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, and guest lost-response recovery.
- **Status:** **9D.1 ready for commit, push & remote CI verification.** Phases `9D.2`–`9D.6` and `9E` have not started.
