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
- **Status:** **9D.1 COMPLETE & CI-VERIFIED (`a8eaf64` / CI `51757564570` `5/5` Passed: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`).**

## 9D.2 — Order Detail, Immutable Snapshots, Financial Breakdown & Independent Lifecycles

- **Scope:** Implemented lazy `/orders/:orderId` (`OrderDetailPage`) backed by generated OpenAPI DTOs (`MerchantOrderDetailResponse`, `OrderPaymentSummaryResponse`, `MerchantCodCollectionView`, `OrderShipmentsResponse`, `ShipmentTrackingHistoryResponse`), modular snapshot/financial/lifecycle cards, strict `ORDER_VIEW` vs `ORDER_FULFILMENT_VIEW` query gating (zero financial API calls for `FULFILMENT` role), lazy shipment tracking expansion, unit tests (`order-detail-9d2.test.tsx`), and live disposable acceptance (`verify-9d2.mjs`). Zero backend Java or Flyway modifications were required.
- **Files Added / Updated:**
  - `packages/api-client/src/index.ts` (re-exported 16 order detail, payment summary, COD, shipment, and tracking types).
  - `apps/merchant-dashboard/src/features/orders/api/orders-api.ts` (`getOrderDetail`, `getOrderPaymentSummary`, `getOrderCodCollection`, `listOrderShipments`, `listShipmentTracking`).
  - `apps/merchant-dashboard/src/features/orders/order-format.ts` (`formatOrderMoney`, `formatGstRateBps`, `getSafeTrackingHref` `https://`-only, `sanitizeOrderReturnSearch`, conservative `computeRemainingUnshippedQty`).
  - `apps/merchant-dashboard/src/features/orders/components/OrderItemsSection.tsx`, `OrderFinancialBreakdown.tsx`, `OrderCustomerAddressCard.tsx`, `OrderLifecyclesSection.tsx`.
  - `apps/merchant-dashboard/src/features/orders/pages/OrderDetailPage.tsx` (full-width `Ordered items`, 2-column `Financial breakdown` + `Customer & shipping snapshot`, 2x2 independent lifecycle cards).
  - `apps/merchant-dashboard/src/app/routing/AppRouter.tsx` (lazy `/orders/:orderId` behind `RequireRoutePermission routeId="orders"`).
  - `apps/merchant-dashboard/src/__tests__/order-detail-9d2.test.tsx` (`3` suites).
  - `apps/merchant-dashboard/e2e/verify-9d2.mjs` & `docs/evidence/phase-9d/9d2-*.png` / `9d2-order-detail-verification.json`.
- **Consolidated Local Verification (`task-6727`, `task-6739`):**
  - `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (`6/6`), `pnpm lint` (`0` errors/warnings), `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate` existing), `git diff --check`: all Passed.
  - `pnpm test`: **`354/354` across `77` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 96/19`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 595.89 kB` / `182.41 kB` gzip, lazy `OrderDetailPage 29.46 kB` / `6.83 kB` gzip, lazy `OrdersPage 10.95 kB` / `3.75 kB` gzip, shared `OrderStatusBadges 6.60 kB` / `2.39 kB` gzip).
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9d2.mjs` -> `LIVE_9D2_ORDER_DETAIL_LIFECYCLES_OK`):**
  - Placed real customized Kitroom COD order (`KR-ATKT-M` qty `2` with `TEXT` `"ASHA"`, `NUMBER` `"07"`, and `OPTION_COMPONENT` `sleeve_patch` `"SELECTED"`) + Loomcraft COD order via HMAC-signed storefront APIs.
  - Verified `"07"` leading zero preserved, `Component units/item: 1 (total 2)`, `Financial breakdown` (`₹4,596.00` + `₹60.00` shipping + `₹49.00` COD fee = `₹4,705.00`, `UNREGISTERED`, `NOT_APPLICABLE`, `Tax-inclusive`), and `COD due` independent from commercial order status & shipments.
  - Verified `FULFILMENT` role saw restricted notices with **`fulfilmentFinancialRequests: 0`** during page load and direct `/payments/` + `/cod-collection` probes returned `403`.
  - Verified `CATALOG` blocked (`Permission required` + `403`), `FINANCE` read-only access allowed, cross-tenant Loomcraft read returned `404`, and `WorkspaceSwitcher` navigated `/orders/{id}` -> `/orders`.
  - Verified `webStorageLen === 0`, `axeViolations: 0` (`wcag2a`/`wcag2aa`/`wcag21aa`/`wcag22aa`), `8/8` responsive viewports (`320..1920`, `overflowWidths=[]`), `4` visually inspected screenshots (`9d2-order-detail.png`, `9d2-financial-breakdown.png`, `9d2-independent-lifecycles.png`, `9d2-order-mobile.png`), and persistent Compose PG untouched (`V061`, `61`, `80` RLS, `orders=0`).

### Acceptance Criteria D24–D51

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| D24 | PASS | Lazy `/orders/:orderId` wired in `AppRouter.tsx` behind `RequireRoutePermission routeId="orders"`. |
| D25 | PASS | Header renders `orderNumber`, timestamp (IST), workspace label, status/method badges, and sanitized `Back to orders` link (no PII params). |
| D26 | PASS | Full-width `Ordered items` table displays all 6 columns cleanly at `1440px` (`9d2-order-detail.png`). |
| D27 | PASS | Product title, SKU, option signature, HSN, GST rate bps, and tax class snapshots rendered accurately. |
| D28 | PASS | Leading-zero `NUMBER` customization `"07"` preserved as exact string in UI & live order (`verify-9d2.mjs`). |
| D29 | PASS | `OPTION_COMPONENT` add-on displays `Component units/item` & total component quantity (`verify-9d2.mjs` & unit test). |
| D30 | PASS | Ordered/allocated/shipped/delivered/unshipped/cancelled/returned/replacement/refunded quantities surfaced accurately. |
| D31 | PASS | Conservative `computeRemainingUnshippedQty` caps against `allocatedQty` (returns `0` on unallocated orders). |
| D32 | PASS | `OrderFinancialBreakdown` renders exact backend integer-paise subtotal, discount, shipping, shipping discount, COD fee, taxable, CGST/SGST/UTGST/IGST, total tax, grand total. |
| D33 | PASS | Policy snapshot (`supplyType`, `gstRegistrationType`, `originStateCode`, `taxInclusivePricing`) rendered without frontend GST recomputation. |
| D34 | PASS | Captured & refunded amounts clearly labelled as derived from loaded transaction/refund records. |
| D35 | PASS | `Customer & shipping snapshot` displays contact & shipping address frozen at checkout; honestly discloses no separate order-level billing address exists (`MerchantOrderDetailResponse`). |
| D36 | PASS | Anonymized/excluded orders (`anonymizedAt` / `historicalCustomerExcluded`) show redacted compliance notice while preserving financial snapshots (`order-detail-9d2.test.tsx`). |
| D37 | PASS | Exception flag badge & banner rendered honestly without hiding order records. |
| D38 | PASS | Commercial `Order status timeline` renders real `statusHistory` transitions, actor types, timestamps, and reasons only. |
| D39 | PASS | `Payment lifecycle` displays gateway transactions, refund records, and `financialExceptionPresent` alert with zero mutate buttons in 9D.2. |
| D40 | PASS | `COD collection ledger` renders independent `DUE`/`COLLECTED`/`RECONCILED`/`FAILED`/`RETURNED` state & amounts with zero collect/reconcile buttons in 9D.2. |
| D41 | PASS | `Shipments & tracking` renders partial/full shipments, SKU quantities, carrier, AWB, invoice badge, and safe `https://`-only tracking links (zero mutate buttons in 9D.2). |
| D42 | PASS | Tracking events loaded lazily only when clicking `View tracking events` (`order-detail-9d2.test.tsx`). |
| D43 | PASS | `FULFILMENT` role fires `0` `/payments/` or `/cod-collection` requests on page load and receives `403` on direct probes (`verify-9d2.mjs`). |
| D44 | PASS | `CATALOG` role blocked in UI (`Permission required`) and receives `403` on direct order detail API (`verify-9d2.mjs`). |
| D45 | PASS | `FINANCE` role read-only access verified live across order detail, financial breakdown, COD, and shipments. |
| D46 | PASS | Cross-tenant `GET /merchant/orders/{kitOrderId}` from Loomcraft returns `404`; invalid/other-tenant ID shows clean `Order not found in this workspace`. |
| D47 | PASS | `WorkspaceSwitcher` from `/orders/{id}` redirects safely to `/orders` without leaking prior `orderId` (`verify-9d2.mjs`). |
| D48 | PASS | `8/8` responsive viewports (`320..1920`, `overflowWidths=[]`) & `9d2-order-mobile.png` verified. |
| D49 | PASS | `axe-core` `0` violations across `wcag2a`/`wcag2aa`/`wcag21aa`/`wcag22aa`. |
| D50 | PASS | `webStorageLen === 0`, zero console/page errors, zero PII in URLs/router state. |
| D51 | PASS | `354/354` Vitest, `6/6` builds, `typecheck`/`lint`/`format`/`peers`/`audit`/`git diff --check` passed, persistent PG untouched (`orders=0`). |

- **Status:** **9D.2 COMPLETE & CI-VERIFIED (`850cc78` / CI `51761448109` `5/5` Passed: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`).**

## 9D.3 — Manual Fulfilment, Partial Shipments, Packing, Dispatch & Secure Invoice Downloads

- **Scope:** Implemented full/partial manual shipment creation (`CreateShipmentDialog`), packing without stock deduction or invoice issuance (`PackShipmentDialog`), atomic dispatch deducting base SKU + `OPTION_COMPONENT` allocated stock and issuing sequential ADR-009 invoices (`ManualDispatchDialog`), delivery confirmation without mutating COD state (`DeliverShipmentDialog`), and `ORDER_VIEW`-gated sequential invoice retrieval with fresh on-demand 5-minute presigned PDF downloads (`OrderInvoicesSection`). Zero backend Java or Flyway changes were required.
- **Files Added / Updated:**
  - `packages/api-client/src/index.ts` (re-exported `CreateShipmentItemRequest`, `CreateShipmentRequest`, `DispatchShipmentRequest`).
  - `apps/merchant-dashboard/src/features/orders/api/orders-api.ts` (`createShipment`, `packShipment`, `dispatchShipment`, `deliverShipment`, `listOrderInvoices`, `getInvoiceById` using `MerchantRequestOptions.idempotencyKey`).
  - `apps/merchant-dashboard/src/features/orders/order-format.ts` (`computeCommittedQtyByOrderItem`, `computeEligibleToShipQty`, `validateOptionalHttpsUrl`, `getSafeInvoiceDownloadHref`).
  - `apps/merchant-dashboard/src/features/orders/components/CreateShipmentDialog.tsx`, `ShipmentActionDialogs.tsx`, `OrderInvoicesSection.tsx` (allows loopback HTTP presigned URLs **strictly** when `!config.isProduction || hostname is localhost/127.0.0.1`; non-loopback production hosts strictly require `https://`).
  - `apps/merchant-dashboard/src/features/orders/components/OrderLifecyclesSection.tsx` (wired `ORDER_FULFIL_SHIP`-gated `Create shipment`, `Pack shipment`, `Dispatch shipment`, `Mark delivered` controls via `headerAction` and `PermissionGate`).
  - `apps/merchant-dashboard/src/features/orders/pages/OrderDetailPage.tsx` (wired `OrderInvoicesSection`, dialog state, action banner, and invalidation of `orderDetail`, `orders`, and `inventory` query caches).
  - `apps/merchant-dashboard/src/__tests__/manual-fulfilment-9d3.test.tsx` (`3` suites covering conservative quantity math, URL security, partial `create -> pack -> dispatch -> PDF download`, `Idempotency-Key`, `FINANCE` read-only, and uncertain network timeout blind-resubmit block).
  - Hardened cold `React.lazy` timeouts under parallel `pnpm -r test` load in `auth-9a3.test.tsx`, `foundation-9a1.test.tsx`, `product-editor-9b2.test.tsx`, and `product-media-9b4.test.tsx` (and silenced harmless `undefined` query mock warning in `auth-9a3.test.tsx`).
  - `apps/merchant-dashboard/e2e/verify-9d3.mjs` & `docs/evidence/phase-9d/9d3-*.png` / `9d3-fulfilment-verification.json`.
- **Consolidated Local Verification (`task-6886`):**
  - `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (`6/6`), `pnpm lint` (`0` errors/warnings), `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate` existing), `git diff --check`: all Passed.
  - `pnpm test`: **`357/357` across `78` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 99/20`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 595.90 kB` / `182.41 kB` gzip, lazy `OrderDetailPage 49.25 kB` / `12.66 kB` gzip, lazy `OrdersPage 10.95 kB` / `3.75 kB` gzip, shared `OrderStatusBadges 8.39 kB` / `2.79 kB` gzip).
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9d3.mjs` -> `LIVE_9D3_MANUAL_FULFILMENT_INVOICING_OK`, isolated PostgreSQL + Redis + MinIO `pgsty/silo`):**
  - Placed real customized Kitroom COD order (`KR-ATKT-M` qty `2` + `ASHA` + `"07"` + `sleeve_patch` `OPTION_COMPONENT`).
  - Stock ledger progression:
    - Before order: SKU `{onHand: 12, reserved: 0, allocated: 0}`, component `{onHand: 25, reserved: 0, allocated: 0}`.
    - After COD order: SKU `{12, 0, 2}`, component `{25, 0, 2}`.
    - After `Create shipment` (qty `1`) & `Pack shipment`: SKU `{12, 0, 2}`, component `{25, 0, 2}`, `0` invoices.
    - After `Dispatch shipment` #1: SKU `{11, 0, 1}`, component `{24, 0, 1}`, sequential `INV-MAIN-00001` (`₹2,407.00`, `PDF: READY`).
    - Downloaded signed PDF from isolated MinIO -> HTTP `200`, **`%PDF-` magic bytes verified**, `15,408` bytes, never saved to web storage (`webStorageLen === 0`).
    - After partial shipment #2 (eligible qty showed `1`) -> pack -> dispatch: SKU `{10, 0, 0}`, component `{23, 0, 0}`, `INV-MAIN-00002` (`₹2,298.00`, `PDF: READY`; `₹2,407.00 + ₹2,298.00 === ₹4,705.00` exact paisa reconciliation!).
  - Rejected direct over-ship `POST` with `409`; cross-tenant Loomcraft shipment/invoice probes returned `404`.
  - Delivered both shipments via UI -> order `COMPLETED`, **`COD due` unchanged** (`codRemainedDueAfterDelivery: true`).
  - Verified `FULFILMENT` role fired `0` `/invoices` requests on load (`Invoices restricted`) and received `403` on direct `/invoices`; verified `FINANCE` role saw read-only shipments + `Download PDF`, zero mutate buttons, and received `403` on `POST /shipments`.
  - Verified `axeViolations: 0` (`wcag2a`/`wcag2aa`/`wcag21aa`/`wcag22aa`), `8/8` responsive viewports (`320..1920`, `overflowWidths=[]`), `6` visually inspected screenshots (`9d3-create-partial-shipment.png`, `9d3-pack-shipment.png`, `9d3-manual-dispatch.png`, `9d3-partial-fulfilment.png`, `9d3-invoice-download.png`, `9d3-mobile-fulfilment.png`), and persistent Compose PG untouched (`V061`, `61`, `80` RLS, `orders=0`, `onHand=135`).

### Acceptance Criteria D52–D89

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| D52–D54 | PASS | `CreateShipmentDialog` enforces `ORDER_FULFIL_SHIP`, computes conservative `eligible` qty subtracting committed shipments, and blocks zero/excess/non-integer values. |
| D55–D57 | PASS | Optional `carrier`, `trackingNumber`, and `https://`-only `trackingUrl` validated; `Idempotency-Key` generated once per submit attempt via `crypto.randomUUID()`. |
| D58–D60 | PASS | Creating `DRAFT` partial shipment leaves SKU/component stock unchanged and issues `0` invoices (`verify-9d3.mjs`). |
| D61–D64 | PASS | `PackShipmentDialog` displays customization snapshots (`"07"`, `OPTION_COMPONENT`), moves `DRAFT -> PACKED` & order `-> PROCESSING`, leaves stock & invoices untouched (`verify-9d3.mjs`). |
| D65–D68 | PASS | `ManualDispatchDialog` sends `Idempotency-Key`, discloses provider rules if linked, atomically deducts exact SKU (`12->11->10`) & component (`25->24->23`) stock, and issues sequential ADR-009 invoices (`INV-MAIN-00001`, `INV-MAIN-00002`). |
| D69–D70 | PASS | Partial shipment #2 accurately caps eligible quantity at `1`; direct API over-ship rejected with `409` (`verify-9d3.mjs`). |
| D71–D73 | PASS | `DeliverShipmentDialog` transitions shipments `-> DELIVERED` and order `-> COMPLETED` without modifying COD state (`COD due` preserved). |
| D74–D76 | PASS | `captureRequestScope` / `isScopeCurrent` / `beginPendingMutation` fence mutations; network/5xx timeout blocks blind resubmit and refreshes order/shipments/inventory (`manual-fulfilment-9d3.test.tsx`). |
| D77–D80 | PASS | `OrderInvoicesSection` lists sequential invoices, fiscal series, PoS, GST breakdown, and `pdfStatus` (`READY`/`PENDING`/`FAILED`); `Download PDF` fetches a fresh 5-min signed URL on demand, discloses non-revocable bearer TTL, and never stores signed URLs in browser storage (`%PDF-`, `15,408` bytes verified live). |
| D81–D82 | PASS | Built-SPA loopback HTTP guard allows `http://127.0.0.1` / `localhost` presigned URLs only on loopback origins; non-loopback production hosts strictly require `https://` (`manual-fulfilment-9d3.test.tsx` + `verify-9d3.mjs`). |
| D83–D85 | PASS | `FULFILMENT` allowed ship/pack/dispatch/deliver with `0` `/invoices` calls & `403` direct API; `FINANCE` read-only with `Download PDF` & `403` `POST /shipments`; cross-tenant Loomcraft shipment & invoice probes return `404`. |
| D86–D89 | PASS | `0` axe violations (`wcag2a`/`wcag2aa`/`wcag21aa`/`wcag22aa`), `8/8` responsive widths (`0` overflow), `6` screenshots visually inspected, `357/357` Vitest, `6/6` builds, `typecheck`/`lint`/`format`/`peers`/`audit`/`git diff --check` passed, persistent PG untouched. |

### Honest Phase 9D.1–9D.3 Boundaries & Preserved Open Gates

- **Deferred Scope (Not Started):** `9D.4` (Shiprocket courier integration, delivery exceptions, RTO, manual fallback), `9D.5` (COD collection/remittance recording, payment reconciliation & financial permissions), `9D.6` (Phase 9D closure & full backend regression), and `9E`.
- **Pre-existing Shell Advisory:** `wcag21a` (`label-content-name-mismatch`, `3` nodes) strictly on shared `MerchantSidebar` / `WorkspaceSwitcher` chrome (`0` violations inside `OrdersPage` / `OrderDetailPage` / fulfilment dialogs).
- **Remaining Open Gates Preserved:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, and guest lost-response recovery.
- **Status:** **9D.3 COMPLETE & CI-VERIFIED (`88c9459` / CI `51767036808` `5/5` Passed: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`).**

## 9D.4 — Shiprocket Operations, Ambiguity Recovery, Manual Fallback, Exceptions & RTO

- **Scope:** Implemented masked `INTEGRATIONS_MANAGE`-only shipping connection availability banner (`ShippingConnectionBanner`), Shiprocket shipment orchestration modal (`ShiprocketShipmentDialog`: mode, courier serviceability check, parcel overrides, leased `POST /shiprocket/create` with `Idempotency-Key`, genuine `TIMEOUT_AMBIGUOUS` warning + explicit `Reconcile provider status` without duplicate creation or unsafe fallback, AWB assignment, and pickup scheduling), delivery exception (`ShipmentExceptionDialog`), RTO / physical receipt Phase 7C handoff (`ShipmentRtoDialog`), and guarded manual fallback (`ManualFallbackDialog`). Zero backend Java or Flyway modifications were required.
- **Files Added / Updated:**
  - `packages/api-client/src/index.ts` (re-exported `AssignShiprocketAwbRequest`, `CourierOption`, `CreateShiprocketShipmentRequest`, `ManualFallbackRequest`, `RecordShipmentExceptionRequest`, `RecordShipmentRtoRequest`, `ShippingConnectionListResponse`, `ShippingConnectionView`, `ShiprocketServiceabilityResponse`).
  - `apps/merchant-dashboard/src/features/orders/api/orders-api.ts` (`listShippingConnections`, `checkShiprocketServiceability`, `createShiprocketShipment`, `assignShiprocketAwb`, `scheduleShiprocketPickup`, `recordShipmentException`, `recordShipmentRto`, `switchShipmentToManualFallback`).
  - `apps/merchant-dashboard/src/features/orders/components/ShippingConnectionBanner.tsx`, `ShiprocketShipmentDialog.tsx`, `ShipmentLifecycleDialogs.tsx`.
  - `apps/merchant-dashboard/src/features/orders/components/OrderLifecyclesSection.tsx`, `apps/merchant-dashboard/src/features/orders/pages/OrderDetailPage.tsx` (wired `INTEGRATIONS_MANAGE`-gated connection query + `ORDER_FULFIL_SHIP` action buttons & `RETURNED_TO_ORIGIN` inspection handoff notice).
  - `apps/merchant-dashboard/src/__tests__/shipment-shipping-9d4.test.tsx` (`2` suites) & cold lazy timeout hardening in `catalog-closure-9b6.test.tsx` (`15000ms` / `10000ms` under parallel `pnpm -r test`).
  - `apps/merchant-dashboard/e2e/orders-e2e-helpers.mjs` (`extraEnv` hook), `apps/merchant-dashboard/e2e/verify-9d4.mjs`, and `docs/evidence/phase-9d/9d4-*.png` / `9d4-shipping-verification.json`.
- **Consolidated Local Verification (`task-7090`):**
  - `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (`6/6`), `pnpm lint` (`0` errors/warnings), `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate` existing), `git diff --check`: all Passed.
  - `pnpm test`: **`359/359` across `79` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 101/21`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 595.90 kB` / `182.41 kB` gzip, lazy `OrderDetailPage 70.10 kB` / `17.79 kB` gzip, `OrdersPage 10.95 kB` / `3.75 kB` gzip).
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9d4.mjs` -> `LIVE_9D4_SHIPPING_TRACKING_RTO_OK`, `docs/evidence/phase-9d/9d4-shipping-verification.json`):**
  - Ran in-process Node mock Shiprocket server (`6` endpoints matching `MockShiprocketServer`) over isolated PostgreSQL + Redis + MinIO (`800ms` read timeout, `30s` operation lease).
  - Configured LIVE shipping connection via `PUT /api/v1/merchant/integrations/shipping`; verified masked banner (`Pickup: Bengaluru Main`, zero passwords/tokens/`encryptionKeyId` in DOM).
  - Checked courier serviceability (`Delhivery Air`, `₹72.5 + ₹25 COD`, `Origin 560001 -> Delivery 560001`).
  - Triggered genuine timeout ambiguity (`1400ms` create stall + transient `503` on initial lookup): backend persisted `TIMEOUT_AMBIGUOUS` and returned `SHIPPING_OUTCOME_UNRESOLVED`; UI warned against manual fallback and switched CTA to `Reconcile provider status`.
  - Direct `POST /manual-fallback` probe while ambiguous returned **`409`**.
  - Clicking `Reconcile provider status` resolved `SR ID: 8001` with **`remoteCreateCalls: 1`** (zero duplicate remote creation).
  - Assigned `AWB: SR-AWB-101`, scheduled pickup `PKP-9901`, packed & dispatched (`stock 12 -> 11`, `INV-MAIN-00001` `PDF: READY`).
  - Recorded `CUSTOMER_UNAVAILABLE` delivery exception, initiated `RTO`, and confirmed physical `RETURNED_TO_ORIGIN` receipt: **`stockAfterRto: 11`** (zero blind restock), **`refundCountAfterRto: 0`**, **`codRemainedDueAfterRto: true`**.
  - Verified clean manual fallback on Order B (`Local Runner`), removing `Shiprocket actions` button while preserving shipment ID & line quantities.
  - Verified `MANAGER` fired **`0`** `/integrations/shipping` requests, `FINANCE` received **`403`** on `POST /shiprocket/create`, and cross-tenant Loomcraft serviceability probe returned **`403`**.
  - Verified `webStorageLen === 0`, `axeViolations: 0` (`wcag2a`/`wcag2aa`/`wcag21aa`/`wcag22aa`), `8/8` responsive viewports (`320..1920`, `overflowWidths=[]`), all `6` `9d4-*.png` screenshots visually inspected (`9d4-shiprocket-operation.png`, `9d4-provider-ambiguity.png`, `9d4-manual-fallback.png`, `9d4-tracking-exception.png`, `9d4-rto-status.png`, `9d4-shipping-mobile.png`), and persistent Compose PG untouched (`V061`, `61`, `80` RLS, `orders=0`, `onHand=135`).

### Acceptance Criteria D90–D120

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| D90–D93 | PASS | `ShippingConnectionBanner` gated strictly by `INTEGRATIONS_MANAGE` (`MANAGER` fires `0` `/integrations/shipping` calls); zero secrets/encryption metadata exposed. |
| D94–D98 | PASS | `ShiprocketShipmentDialog` supports `TEST`/`LIVE` mode, lane serviceability check, courier selection, and validated optional parcel overrides (`0.5..500 cm`). |
| D99–D104 | PASS | Leased `POST /shiprocket/create` (`Idempotency-Key`), genuine `TIMEOUT_AMBIGUOUS` handling, warning banner blocking blind retry/fallback, and `Reconcile provider status` resolving with `remoteCreateCalls === 1`. |
| D105–D108 | PASS | `Assign AWB` (`SR-AWB-101`), `Schedule pickup` (`PKP-9901`), pack & dispatch (`stock 12 -> 11`, `INV-MAIN-00001` `PDF: READY`) verified live. |
| D109–D111 | PASS | `ManualFallbackDialog` blocks ambiguous fallback (`409` verified live) and enables clean manual fallback on unleased `DRAFT` Order B (`Shiprocket actions` hidden post-switch). |
| D112–D115 | PASS | `ShipmentExceptionDialog` (`CUSTOMER_UNAVAILABLE`) and `ShipmentRtoDialog` (`RTO -> RETURNED_TO_ORIGIN`) preserve `stockAfterRto === 11`, `0` auto-refunds, `COD due`, and Phase 7C inspection handoff notice. |
| D116 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend exposes no merchant manifest/label PDF endpoints, separate shipping-operations list endpoint, or standalone manual reconcile route beyond `POST /shiprocket/create`. |
| D117–D120 | PASS | `FINANCE` `403`, cross-tenant `403`, `webStorageLen === 0`, `axeViolations === 0`, `8/8` widths (`0` overflow), `6` inspected screenshots, `359/359` Vitest, `6/6` builds, persistent PG untouched. |

### Honest Phase 9D.4 Boundaries & Preserved Open Gates

- **Deferred Scope (Not Started):** `9D.5` (COD collection/remittance recording, payment reconciliation & financial RBAC), `9D.6` (shared shell `wcag21a` remediation, full backend regression & Phase 9D closure), `9E`, and `9G` (credential settings forms).
- **Pre-existing Shell Advisory:** `wcag21a` (`label-content-name-mismatch`, `3` nodes) strictly on shared `MerchantSidebar` / `WorkspaceSwitcher` chrome (slated for `9D.6`).
- **Remaining Open Gates Preserved:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, and guest lost-response recovery.
- **Status:** **9D.4 COMPLETE & CI-VERIFIED (`411bb56` / CI `51773458954` `5/5` Passed: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`).**

## 9D.5 — COD Collection, Remittance Reconciliation, Exception Queue & Financial RBAC

- **Scope:** Implemented step-up MFA + `Idempotency-Key` COD cash collection (`CodCollectionDialog`: `DUE -> COLLECTED`, `ORDER_VIEW`) and bank remittance reconciliation (`CodReconciliationDialog`: `COLLECTED -> RECONCILED`, `FINANCE_EXPORT`) reusing `StepUpProvider`, `parseInrToPaise`, and `formatPaiseToInput`; enriched `OrderLifecyclesSection` with refund/exception reconciliation fields, COD audit evidence/actor metadata, and RBAC-gated buttons; added lazy `/orders/reconciliation` (`ReconciliationPage`) with cursor-paginated COD collections ledger (`status` filter, page size, expired-cursor recovery) and real `GET /api/v1/merchant/refunds` payment/refund exception queue; added `ORDER_VIEW`-gated tab bar on `OrdersPage`. Zero backend Java or Flyway modifications were required.
- **Files Added / Updated:**
  - `packages/api-client/src/index.ts` (re-exported `MerchantCodCollectionPageResponse`, `MerchantRefundListResponse`, `ReconcileCodCollectionRequest`, `RecordCodCollectionRequest`).
  - `apps/merchant-dashboard/src/features/orders/api/orders-api.ts` (`listCodCollections`, `recordCodCollection`, `reconcileCodCollection`, `listRefundsAndExceptions`).
  - `apps/merchant-dashboard/src/features/orders/components/CodActionDialogs.tsx` (`CodCollectionDialog`, `CodReconciliationDialog` with exact-INR verification, `MFA_STEP_UP_REQUIRED` forced step-up recovery preserving `Idempotency-Key`, uncertain-outcome blind-resubmit block, and scope fencing).
  - `apps/merchant-dashboard/src/features/orders/components/OrderLifecyclesSection.tsx` & `apps/merchant-dashboard/src/features/orders/pages/OrderDetailPage.tsx` (wired COD collect/reconcile dialogs, neutral `{ title, message }` banner, enriched refund reconciliation metadata, and honest `FINANCE_EXPORT` notice for non-finance roles).
  - `apps/merchant-dashboard/src/features/orders/pages/ReconciliationPage.tsx`, `OrdersPage.tsx`, and `apps/merchant-dashboard/src/app/routing/AppRouter.tsx` (lazy `/orders/reconciliation` route before `/orders/:orderId`, unclipped mobile `<EmptyState>` outside table scroll wrapper).
  - `apps/merchant-dashboard/src/__tests__/cod-payment-reconciliation-9d5.test.tsx` (`3` suites).
  - `apps/merchant-dashboard/e2e/verify-9d5.mjs` & `docs/evidence/phase-9d/9d5-*.png` / `9d5-financial-verification.json`.
- **Consolidated Local Verification (`task-7217`):**
  - `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (`6/6`), `pnpm lint` (`0` errors/warnings), `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate` existing), `git diff --check`: all Passed.
  - `pnpm test`: **`362/362` across `80` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 104/22`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 596.48 kB` / `182.53 kB` gzip, lazy `OrderDetailPage 73.75 kB` / `18.35 kB` gzip, `ReconciliationPage 11.96 kB` / `3.69 kB` gzip, `OrdersPage 11.36 kB` / `3.88 kB` gzip, `CodActionDialogs 9.13 kB` / `3.34 kB` gzip).
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9d5.mjs` -> `LIVE_9D5_COD_PAYMENT_RECONCILIATION_OK`, `docs/evidence/phase-9d/9d5-financial-verification.json`):**
  - Delivered real Kitroom COD order (`expectedPaise: 210800`) via UI and confirmed `COD due` stayed unchanged post-delivery.
  - Expired `merchant_sessions.mfa_verified_at` (`-20m`): direct `POST /cod-collect` returned **`403 MFA_STEP_UP_REQUIRED`**; clicking `Record cash collected` -> `Confirm cash collected` opened the real **`Verify your identity`** Step-Up MFA modal, accepted a fresh TOTP code (next 30s counter), replayed with the same `Idempotency-Key`, and transitioned `DUE -> COLLECTED`.
  - Verified duplicate `POST /cod-collect` with a fresh key returned **`409`**; cross-tenant Loomcraft COD probe returned **`403`**.
  - Verified plain `MANAGER` (no `FINANCE_EXPORT`) saw `"Remittance reconciliation requires FINANCE_EXPORT permission."`, zero `Reconcile remittance` button, and direct `POST /cod-reconcile` returned **`403`**.
  - Verified `FINANCE` (`ORDER_VIEW` + `FINANCE_EXPORT`) reconciled from `/orders/reconciliation` (`UTR-HDFC-20261225-001`, DB status **`RECONCILED`**) while direct `POST /shipments` with valid `orderItemId` + `Idempotency-Key` returned **`403`**.
  - Verified `FULFILMENT` visiting `/orders/reconciliation` saw `Access restricted` and fired **`0`** `/cod-collections` or `/merchant/refunds` requests.
  - Verified `webStorageLen === 0`, `axeViolations: 0` (`wcag2a`/`wcag2aa`/`wcag21aa`/`wcag22aa`), `8/8` responsive viewports (`320..1920`, `overflowWidths=[]`), all `4` `9d5-*.png` screenshots visually inspected (`9d5-cod-collection.png`, `9d5-cod-reconciliation.png`, `9d5-payment-reconciliation-queue.png`, `9d5-financial-mobile.png`), and persistent Compose PG untouched (`V061`, `61`, `80` RLS, `orders=0`, `onHand=135`).

### Acceptance Criteria D121–D154

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| D121–D127 | PASS | `CodCollectionDialog` enforces exact BigInt INR equality (`parseInrToPaise`), required `collectionSource` & `collectionEvidence`, optional UTC timestamp `<= now+5m`, and durable `Idempotency-Key`. |
| D128–D132 | PASS | Real Step-Up MFA enforcement (`403 MFA_STEP_UP_REQUIRED` live + `Verify your identity` TOTP modal recovery preserving `Idempotency-Key`) and uncertain-outcome blind-resubmit block (`cod-payment-reconciliation-9d5.test.tsx`). |
| D133–D139 | PASS | `CodReconciliationDialog` enforces `FINANCE_EXPORT`, exact collected-amount equality, required `remittanceRef`, `Idempotency-Key`, and transitions `COLLECTED -> RECONCILED` (`dbCodStatus: RECONCILED`). |
| D140–D144 | PASS | `ReconciliationPage` (`/orders/reconciliation`) provides real cursor-paginated COD collections ledger (`status` filter, page size, expired-cursor recovery) and `GET /api/v1/merchant/refunds` exception queue (renders `TIMEOUT_AMBIGUOUS`, `attempts`, `providerRefundId`, and honest empty state with zero fake rows). |
| D145 | NOT_APPLICABLE_TO_SUPPORTED_CONTRACT | Backend exposes no manual fake-capture mutation or manual refund initiation trigger inside Phase 9D; background workers reconcile pending captures/gateway refunds, and refund/credit-note UI belongs to Phase 9E. |
| D146–D150 | PASS | Plain `MANAGER` `403` on reconcile, `FINANCE` `403` on `POST /shipments`, `FULFILMENT` `0` financial queue calls & `Access restricted`, duplicate collect `409`, cross-tenant Loomcraft `403`. |
| D151–D154 | PASS | `webStorageLen === 0`, `axeViolations === 0`, `8/8` responsive widths (`0` overflow), `4` inspected screenshots (unclipped mobile empty state verified), `362/362` Vitest, `6/6` builds, persistent PG untouched. |

### Honest Phase 9D.5 Boundaries & Preserved Open Gates

- **Deferred Scope (Not Started):** `9D.6` (shared shell `wcag21a` remediation, full `wcag2a`/`wcag2aa`/`wcag21a`/`wcag21aa`/`wcag22aa` regression, focused backend PostgreSQL regression, Golden Journeys `A`–`R` & Phase 9D closure), `9E` (returns inspection, exchanges, manual refund execution, credit notes), and `9G` (credential settings forms).
- **Pre-existing Shell Advisory:** `wcag21a` (`label-content-name-mismatch`, `3` nodes) strictly on shared `MerchantSidebar` / `WorkspaceSwitcher` chrome (slated for `9D.6`).
- **Remaining Open Gates Preserved:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, and guest lost-response recovery.
- **Status:** **9D.5 COMPLETE & CI-VERIFIED (`ceb2213` / CI `51778540830` `5/5` Passed: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`).**

## 9D.6 — Shared Shell `wcag21a` Remediation, Integrated Regression, Security & Phase 9D Closure

- **Scope:** Remediated all `3` previously disclosed `wcag21a` `label-content-name-mismatch` (`serious`) violations in shared merchant shell chrome (`MerchantSidebar.tsx`, `WorkspaceSwitcher.tsx`) without disabling any axe rules, updated matching test/E2E selectors (`shell-9a2.test.tsx`, `inventory-detail-9c2.test.tsx`, `workspace-9a4.test.tsx`, `verify-9a2.mjs`, `verify-9a6.mjs`), hardened cold lazy heading timeouts in `customization-editor-9b3.test.tsx`, added `orders-closure-9d6.test.tsx` (`2` suites), executed full 5-tag `axe-core` audit + integrated closure smoke (`verify-9d6.mjs`), ran focused 15-suite backend PostgreSQL regression + `pnpm openapi:check`, and closed Phase **9D**. Zero backend Java or Flyway changes (`DATABASE_UPGRADE_NOT_APPLICABLE`, schema remains `V061`).
- **Accessibility Fixes (WCAG 2.5.3 Label in Name):**
  - `MerchantSidebar.tsx:77`: Removed redundant `aria-label` when expanded so the accessible name derives straight from the visible `CommerceOS` + `Merchant` text (retaining `aria-label={`${brandName} Merchant overview`}` only in icon-only compact mode).
  - `MerchantSidebar.tsx:174`: Updated `aria-label` to `"Collapse sidebar navigation"` / `"Expand sidebar navigation"` so it starts with the exact visible text `"Collapse sidebar"`.
  - `WorkspaceSwitcher.tsx:142`: Updated `aria-label` to `` `${currentLabel} — switch workspace` `` so it starts with the exact visible tenant name.
- **5-Tag `axe-core` Regression (`docs/evidence/phase-9d/9d6-accessibility-regression.json`):**
  - Tags audited: `["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"]`.
  - States passed (`0` critical/serious/moderate/minor violations across **all `5` states**):
    1. `orders-expanded-multi-workspace-1440` (`0` violations)
    2. `orders-collapsed-sidebar-1440` (`0` violations)
    3. `order-detail-reconciled-1440` (`0` violations)
    4. `reconciliation-queue-1440` (`0` violations)
    5. `orders-mobile-390` (`0` violations)
- **Live Integrated Closure (`apps/merchant-dashboard/e2e/verify-9d6.mjs` -> `LIVE_9D6_ORDERS_FULFILMENT_CLOSURE_OK`, `docs/evidence/phase-9d/9d6-closure-verification.json`):**
  - Full lifecycle over isolated PG + Redis + MinIO (`stockBefore: 12 -> stockAfter: 11`, `INV-MAIN-00001` `PDF: READY`, `COD due` preserved on delivery, `COLLECTED -> RECONCILED` with `UTR-9D6-CLOSURE-01`, multi-workspace switch Kitroom -> Loomcraft isolating `LC-IWUA-ONE` order).
  - RBAC, session expiry & membership revocation: `managerOrders: 200`, `managerReconcile: 403`, `managerExpiredSession: 401`, `catalogOrders: 403`, `fulfilmentCodCollections: 403`, `fulfilmentInvoices: 403`, `financeShip: 403`, `financeRevokedMembership: 403`.
  - `8/8` responsive viewports (`320..1920`, `overflowWidths: []`), `webStorageLen: 0`, visually inspected `docs/evidence/phase-9d/9d6-orders-closure-desktop.png` & `9d6-orders-closure-mobile.png`.
  - External SQL backups verified intact: `commerceos-pre-7d6-v055-20261216.sql` (`1,001,642` bytes) and `commerceos-pre-7e6-v059-20261217.sql` (`537,525` bytes).
  - Persistent Compose PostgreSQL identical before/after (`V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `tenants=2`, `products=9`, `orders=0`, `carts=31`, `shoppers=4`, `users=0`, `memberships=0`, `stockRows=13`, `onHand=135`, `movements=13`, `audit=83`).
- **Focused Backend Regression & OpenAPI Sync (`task-7305`):**
  - **`62/62` tests across `15` Surefire suites (`0` failures, `0` errors, `0` skipped):** `CheckoutAtomicOrderOrchestrationIntegrationTest` (`6`), `CheckoutCodEligibilityAndPlacementIntegrationTest` (`5`), `CodCollectionLifecycleAndConcurrencyIntegrationTest` (`4`), `MerchantCodCollectionApiAndSecurityIntegrationTest` (`4`), `FulfilmentAndInvoiceSecurityIntegrationTest` (`2`), `FulfilmentLifecycleAndConcurrencyIntegrationTest` (`12`), `ShipmentExceptionsRtoAndFallbackIntegrationTest` (`2`), `ShiprocketOrchestrationIntegrationTest` (`4`), `OrderApiAndIdempotencyIntegrationTest` (`4`), `OrderSnapshotAndNumberingIntegrationTest` (`3`), `OrderSchemaAndRlsIntegrationTest` (`2`), `PaymentCaptureProcessingIntegrationTest` (`6`), `PaymentLateCaptureRecoveryIntegrationTest` (`3`), `PaymentApiAndCallbackSecurityIntegrationTest` (`4`), `OpenApiContractSyncTest` (`1`).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest` `1/1`, zero OpenAPI / TypeScript drift).
- **Final Workspace Quality Gates (`task-7329` / `task-7337` / `task-7344`):**
  - `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (`6/6`), `pnpm lint` (`0` errors/warnings), `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate` existing transitive advisories), `git diff --check`: all Passed.
  - `pnpm -r --workspace-concurrency=1 test`: **`364/364` across `81` files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `platform-admin 1/1`, `merchant-dashboard 106/23`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 596.48 kB` / `182.52 kB` gzip, `OrderDetailPage 73.75 kB` / `18.35 kB` gzip, `ReconciliationPage 11.96 kB` / `3.69 kB` gzip, `OrdersPage 11.36 kB` / `3.88 kB` gzip, `CodActionDialogs 9.13 kB` / `3.34 kB` gzip).

### Acceptance Criteria D155–D175

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| D155–D158 | PASS | Fixed all 3 `wcag21a` `label-content-name-mismatch` shell defects (`MerchantSidebar.tsx`, `WorkspaceSwitcher.tsx`) with unit regression (`orders-closure-9d6.test.tsx`). |
| D159–D162 | PASS | `axe-core` with all `5` tags (`wcag2a`, `wcag2aa`, `wcag21a`, `wcag21aa`, `wcag22aa`) returned `0` violations across `5/5` states (`9d6-accessibility-regression.json`). |
| D163–D167 | PASS | Full RBAC, session-expiry (`401`), membership-revocation (`403`), cross-tenant (`403`/`404`), and multi-workspace switch isolation verified live (`verify-9d6.mjs`). |
| D168–D170 | PASS | Focused 15-suite backend PostgreSQL regression passed `62/62` + `pnpm openapi:check` zero drift (`task-7305`). |
| D171–D172 | PASS | `DATABASE_UPGRADE_NOT_APPLICABLE` (zero schema changes; `V061`, `61` migrations, `80` `FORCE RLS` untouched) and external SQL backups verified exact byte counts. |
| D173–D175 | PASS | `364/364` Vitest (`81` files), `6/6` builds, `8/8` responsive widths (`0` overflow), `2` inspected closure screenshots, persistent PG untouched, ready for final push & remote CI. |

### Golden Journeys A–R Closure Summary

| Journey | Scope | Status & Checkpoint |
|---|---|---|
| A–C | Orders queue discovery, filters, search, pagination, cross-tenant workspace switch | PASS (`9D.1` `a8eaf64` / `51757564570`, `9D.6`) |
| D–F | Order detail immutable snapshots, customization `"07"` & `OPTION_COMPONENT`, GST breakdown, independent lifecycles | PASS (`9D.2` `850cc78` / `51761448109`) |
| G–I | Partial shipment creation, packing (no stock/invoice), dispatch deduction + sequential ADR-009 PDF download | PASS (`9D.3` `88c9459` / `51767036808`, `9D.6`) |
| J–L | Shiprocket serviceability, `TIMEOUT_AMBIGUOUS`, `409` blocked fallback, reconcile (`createCalls=1`), AWB/pickup, exception, RTO receipt (zero blind restock) | PASS (`9D.4` `411bb56` / `51773458954`) |
| M–O | Clean manual fallback, COD `DUE -> COLLECTED` (step-up MFA modal + `Idempotency-Key`), `COLLECTED -> RECONCILED` (`FINANCE_EXPORT`) | PASS (`9D.4`, `9D.5` `ceb2213` / `51778540830`, `9D.6`) |
| P–R | Reconciliation exception queue, 5-role RBAC + session expiry + membership revocation, 5-tag `axe-core` `0` violations & DB integrity | PASS (`9D.5`, `9D.6`) |

### Final Phase 9D RBAC Matrix

| Role | `/orders` | `/orders/:id` | `/orders/reconciliation` | Ship / Dispatch / RTO | COD Collect | COD Reconcile (`FINANCE_EXPORT`) | Shipping Connection Banner |
|---|---|---|---|---|---|---|---|
| `OWNER` | Allow (`200`) | Full | Full | Allow | Allow (MFA) | Allow (MFA) | Masked read |
| `MANAGER` (base) | Allow (`200`) | Read + Ship | Read + Collect | Allow | Allow (MFA) | Deny (`403`) | Hidden (`0` calls) |
| `FINANCE` | Allow (`200`) | Read + Invoices | Full | Deny (`403`) | Allow (MFA) | Allow (MFA) | Hidden (`0` calls) |
| `FULFILMENT` | Allow (`200`) | Fulfilment only (`0` finance calls) | Deny UI (`0` calls) / `403` API | Allow | Deny (`403`) | Deny (`403`) | Hidden (`0` calls) |
| `CATALOG` | Deny UI / `403` | Deny UI / `403` | Deny UI / `403` | Deny (`403`) | Deny (`403`) | Deny (`403`) | Hidden (`0` calls) |

### Phase 9D Preserved Open Gates & Boundaries

- **Engineering Boundaries (Not Started):** Phase **9E** (returns inspection, exchanges, manual refund initiation, credit notes, customer directory UI) and Phase **9G** (payment/shipping credential settings forms).
- **Preserved External / Manual Gates:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, guest lost-response recovery, and notification delivery limits.
- **Database Upgrade Classification:** `DATABASE_UPGRADE_NOT_APPLICABLE` (zero migrations added across `9D.1`–`9D.6`; schema remains `V061`, `61/61` applied, `80` `FORCE RLS`).
- **Status:** **9D.6 COMPLETE & CI-VERIFIED (`7fd7fb6` / CI `51785020035` `5/5` Passed: `Workflow, Secret & Repo Hygiene`, `Backend Quality & PostgreSQL Tests`, `OpenAPI Contract & Client Drift`, `Frontend Quality, Types, Tests & Build`, `SCA, SBOM & Container Security`). PHASE 9D COMPLETE.**
