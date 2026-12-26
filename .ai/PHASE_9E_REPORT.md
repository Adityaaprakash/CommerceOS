# CommerceOS — Phase 9E Report (Merchant Customers, Cancellations, Returns, Refunds & Coupons)

Last updated: 2026-12-25 | Baseline entering 9E: **Phase 9D (`9D.1`–`9D.6`) COMPLETE & CI-VERIFIED (`7fd7fb6` / CI `51785020035` `5/5` Passed)**

## 9E.1 — Merchant Customers Workspace, Customer Detail, Order History & DPDP Privacy Presentation

- **Scope:** Replaced the `/customers` placeholder with lazy `CustomersPage` (`/customers`) and `CustomerDetailPage` (`/customers/:customerId`), closed a genuine backend contract gap by adding optional `customerId` filtering on `GET /api/v1/merchant/orders` (using the existing `idx_orders_tenant_customer` index with `ORDER_VIEW` + `CUSTOMER_VIEW` enforcement and cursor-fingerprint binding), synchronized OpenAPI & `@commerceos/api-client`, wired `PRIVACY_MANAGE`-gated DPDP privacy request review & synchronous `DELETE` erasure confirmation (`PrivacyDecisionDialog`), added `customers-workspace-9e1.test.tsx`, and verified live disposable acceptance (`verify-9e1.mjs`). Zero schema or Flyway changes (`V061`, `61/61` applied, `80` `FORCE RLS`).
- **Surgical Backend & API Client Additions:**
  - `apps/backend/src/main/java/com/commerceos/orders/internal/persistence/OrderJdbcRepository.java`: added optional `UUID customerId` to `MerchantOrderFilter` (`WHERE ... customer_id = CAST(:customerId AS uuid)` leveraging `idx_orders_tenant_customer`).
  - `apps/backend/src/main/java/com/commerceos/orders/application/OrderReadService.java`: overloaded `listMerchantOrders` with `customerId` and bound `customerId` into `buildFilterFingerprint(...)` so pagination cursors reject missing or mismatched customer filters (`400`).
  - `apps/backend/src/main/java/com/commerceos/orders/application/MerchantOrderQueryService.java` & `MerchantOrderController.java`: added optional `@RequestParam("customerId") UUID customerId`, requiring both `WorkspacePermission.ORDER_VIEW` and `WorkspacePermission.CUSTOMER_VIEW` whenever `customerId` is supplied (`FINANCE`, `FULFILMENT`, and `CATALOG` denied `403`).
  - `apps/backend/src/test/java/com/commerceos/orders/OrderApiAndIdempotencyIntegrationTest.java`: added `merchantOrdersCustomerIdFilterEnforcesIsolationPaginationAndCustomerViewRbac` covering cursor pagination, guest exclusion, tampered cursor `400`, cross-tenant `403`, and `FINANCE`/`FULFILMENT` `403` enforcement.
  - `packages/api-client/openapi/openapi.json`, `packages/api-client/src/generated/*`, `packages/api-client/src/index.ts`: synchronized `customerId` query parameter and re-exported `MerchantCustomerDetailResponse`, `MerchantCustomerPageResponse`, `MerchantCustomerSummaryResponse`, `ProcessPrivacyRequest`.
- **Frontend Modules Added / Updated:**
  - `apps/merchant-dashboard/src/lib/query/query-keys.ts` (`customerDetail`, `customerOrders`, `privacyRequests` scoped under `merchantQueryKeys.tenant(tenantId)`).
  - `apps/merchant-dashboard/src/features/orders/api/orders-api.ts` (added optional `customerId` filter to `listOrders`).
  - `apps/merchant-dashboard/src/features/customers/api/customers-api.ts` (`listCustomers`, `getCustomerDetail`, `listPrivacyRequests`, `processPrivacyRequest`).
  - `apps/merchant-dashboard/src/features/customers/customer-format.ts` (mirrors `CustomerInputPolicy`: NFC normalization, 3–120 char search validation, control/BiDi rejection, mandatory rejection reason `1–500`, status/type/decision badge metadata, IST formatting).
  - `apps/merchant-dashboard/src/features/customers/components/CustomerStatusBadges.tsx` & `PrivacyDecisionDialog.tsx` (`COMPLETE` / `REJECT` workflow with synchronous DPDP anonymization warning and workspace-switch mutation fencing via `captureRequestScope` / `beginPendingMutation`).
  - `apps/merchant-dashboard/src/features/customers/pages/CustomersPage.tsx` & `CustomerDetailPage.tsx` (masked directory contacts, search PII kept strictly in transient React state, zero URL/storage PII, registered vs guest boundary copy, unmasked detail contacts only on authorized `/customers/:customerId`, honest DPDP anonymized detail + order unlink explanation, permission-gated customer order history).
  - `apps/merchant-dashboard/src/app/routing/AppRouter.tsx` (removed `"customers"` placeholder, lazy-loaded `/customers` & `/customers/:customerId` behind `RequireRoutePermission routeId="customers"`).
  - `apps/merchant-dashboard/src/__tests__/customers-workspace-9e1.test.tsx`, `apps/merchant-dashboard/e2e/orders-e2e-helpers.mjs`, `apps/merchant-dashboard/e2e/verify-9e1.mjs`.
- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed.
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`367/367` across `82` test files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 109/24`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 597.57 kB` / `182.73 kB` gzip, lazy `CustomersPage 16.83 kB` / `5.44 kB` gzip, `CustomerDetailPage 11.15 kB` / `3.47 kB` gzip).
  - `pnpm audit --audit-level=high`: Exit `0` (`0` high/critical; `2` low/moderate transitive advisories retained).
  - **Focused Backend Verification:** Spotless (`890` Java + `7` format files) clean, Checkstyle `0` violations, **`17/17` tests across `7` Surefire suites** (`CustomerAccountAndDirectoryIntegrationTest` `3`, `CustomerConcurrencyIntegrationTest` `2`, `PrivacyAndAnonymizationIntegrationTest` `1`, `ModuleArchitectureTests` `2`, `OpenApiContractSyncTest` `1`, `OrderApiAndIdempotencyIntegrationTest` `5`, `OrderPrivacySecurityAndConcurrencyIntegrationTest` `3`), plus `pnpm openapi:check` (`OpenApiContractSyncTest` `1/1`, zero drift).
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9e1.mjs` -> `LIVE_9E1_CUSTOMER_WORKSPACE_OK`, `docs/evidence/phase-9e/9e1-customers-verification.json`):**
  - Provisioned registered active customer (`Asha Active`, 2 orders + saved address), registered erasable customer (`Vikram Erase`, 1 order + verified `DELETE` DPDP request), guest order (`ORD-2026-00004`, excluded from directory & linked customer orders), and Loomcraft customer (`Meera Loom`).
  - Verified 5-role PII isolation: `FINANCE`, `FULFILMENT`, and `CATALOG` hide `/customers` nav, render `"Permission required"` on `/customers`, and receive `403` across `/merchant/customers`, `/merchant/privacy-requests`, and `/merchant/orders?customerId=...`; `MANAGER` and `OWNER` access directory & detail.
  - Verified masked list contacts (`a***@commerceos.example`, `******3210`, zero unmasked emails in list DOM), `<3` char validation without URL/API pollution, last-4 phone search, guest email 0-hit exclusion, unmasked detail + linked order history (`ORD-2026-00001`, `ORD-2026-00002`), synchronous `DELETE` erasure -> `No matching customers` for erased name/email -> `"Deleted Customer"` anonymized detail banner (`customer_id` detached, archived order snapshot preserved under `/orders`), multi-workspace switch Kitroom -> Loomcraft isolating `Meera Loom` (`404` on cross-tenant probe), `webStorageLen === 0`, `0` console/page errors, `8/8` responsive widths (`320..1920`, `overflowWidths: []`), `4/4` 5-tag `axe-core` states (`0` violations across `wcag2a`/`wcag2aa`/`wcag21a`/`wcag21aa`/`wcag22aa`), visually inspected all `5` `docs/evidence/phase-9e/9e1-*.png` captures (confirming single `Anonymized` badge and single-line table badges/actions), and persistent Compose PG untouched (`V061`, `61`, `80` `FORCE RLS`, `orders=0`, `shoppers=4`, `onHand=135`).

### Acceptance Criteria E01–E25 & Journey A

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| E01–E05 | PASS | `/customers` & `/customers/:customerId` lazy-routed behind `RequireRoutePermission routeId="customers"`, masked list fields only, unmasked authorized detail with `savedAddressCount` without exposing raw delivery street books. |
| E06–E10 | PASS | Search enforces `3–120` chars NFC, excludes BiDi/control chars, keeps `q` strictly in transient React state (`webStorageLen=0`, zero URL params), recovers expired cursors, and excludes guest orders from directory profiles. |
| E11–E15 | PASS | Added optional indexed `customerId` filter on `GET /api/v1/merchant/orders` requiring both `ORDER_VIEW` + `CUSTOMER_VIEW` with cursor-fingerprint binding; `/customers/:customerId` renders paginated linked order history clickable to `/orders/:orderId`. |
| E16–E20 | PASS | `PRIVACY_MANAGE` DPDP queue supports `COMPLETE` / `REJECT` with synchronous erasure confirmation; erased accounts display `"Deleted Customer"`, `Anonymized` status, cleared fields, detached historical order notice, and archived anonymized order snapshot preservation. |
| E21–E25 | PASS | Journey A passed end-to-end (`LIVE_9E1_CUSTOMER_WORKSPACE_OK`), `5`-role RBAC (`OWNER`/`MANAGER` allow; `FINANCE`/`FULFILMENT`/`CATALOG` `403`), cross-tenant `404` & workspace-switch isolation, `4/4` 5-tag `axe-core` `0` violations, `8/8` viewports `0` overflow, `367/367` Vitest, `17/17` focused backend tests, `0` persistent DB mutations. |

### Honest 9E.1 Boundaries & Preserved Open Gates

- **Honest Boundaries (9E.1):** No merchant customer profile editing, manual account deletion outside verified DPDP requests, or customer impersonation exists; customer directory summary omits fabricated lifetime-spend/order-count totals (`NOT_APPLICABLE_TO_SUPPORTED_CONTRACT`), and linked order history shows currently linked non-erased customer orders only (DPDP erasure clears `orders.customer_id`). Cancellations, returns, inspection, exchanges, refunds, credit notes, and coupons remain deferred to `9E.2`–`9E.5`.
- **Database Upgrade Classification:** `DATABASE_UPGRADE_NOT_APPLICABLE` (zero Flyway migrations added; schema remains `V061`, `61/61` applied, `80` `FORCE RLS`).
- **Preserved External / Manual Gates:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP statutory sufficiency reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, and guest lost-response recovery.
- **Status:** **9E.1 Complete & CI-Verified (`8275c3c` / CI `51797498546` `5/5` Passed).**

---

## 9E.2 — Cancellation Requests, Returns Workspace, Approval Review & Malware-Scanned Evidence

- **Scope:** Connected the Phase 7C backend cancellation and return workflows into `apps/merchant-dashboard`, resolved two genuine backend read/filter gaps on merchant returns (`OrderReturnService` + `MerchantReturnController`), synchronized OpenAPI & `@commerceos/api-client`, replaced the `/returns` placeholder with lazy `ReturnsPage` (`/returns`) and `ReturnDetailPage` (`/returns/:returnId`), added post-pack & pre-pack cancellation actions cleanly into `OrderDetailPage` (`OrderCancellationsSection` + `OrderReturnsSummarySection`), added `cancellations-returns-9e2.test.tsx`, and passed end-to-end verification (`verify-9e2.mjs` -> `LIVE_9E2_CANCELLATIONS_RETURNS_EVIDENCE_OK`). Zero schema or Flyway changes (`V061`, `61/61` applied, `80` `FORCE RLS`).
- **Surgical Backend & API Client Additions:**
  - `apps/backend/src/main/java/com/commerceos/orders/application/OrderReturnService.java` & `apps/backend/src/main/java/com/commerceos/orders/api/web/MerchantReturnController.java`: hydrated `evidence` summaries (`withEvidence`) on `merchantList` and `merchantGet`, authorized read access (`GET /api/v1/merchant/returns` and `GET /api/v1/merchant/returns/{requestId}`) across `MERCHANT_RETURN_READ_PERMISSIONS = EnumSet.of(ORDER_CANCEL_APPROVE, ORDER_FULFILMENT_VIEW, ORDER_VIEW, REFUND_INITIATE)`, and added optional `@RequestParam("orderId") UUID orderId` filtering on `GET /api/v1/merchant/returns` while keeping `/approve`, `/reject`, `/exchange` locked to `ORDER_CANCEL_APPROVE`, `/receive` to `ORDER_FULFIL_SHIP`, `/inspect` to `INVENTORY_FULFILMENT_ADJUST`, and `/evidence/**` strictly to `ORDER_VIEW` (excluding `FULFILMENT` from evidence downloads).
  - `apps/backend/src/test/java/com/commerceos/fulfilment/ReturnEvidenceSecurityAndClamAvIntegrationTest.java`: added `assertMerchantReturnListAndEvidenceRbac` verifying read matrix across roles, optional `orderId` filter, evidence metadata presence without `quarantineKey`, and `FULFILMENT` `403` denial on evidence signed URLs.
  - `packages/api-client/openapi/openapi.json`, `packages/api-client/src/generated/types.gen.ts`, `packages/api-client/src/index.ts`: synchronized `orderId` filter parameter on `GET /api/v1/merchant/returns` and re-exported `ReviewCancellationRequest` and `ReviewReturnRequest`.
- **Frontend Modules Added / Updated:**
  - `apps/merchant-dashboard/src/lib/query/query-keys.ts` (`orderCancellations`, `orderReturns`, `returnDetail` scoped under `merchantQueryKeys.tenant(tenantId)`).
  - `apps/merchant-dashboard/src/features/orders/order-format.ts` (`calculateCancellableQty` matching `OrderCancellationService.availableQuantity` for `PENDING_PAYMENT` vs `CONFIRMED`/`PROCESSING`) & `OrderDetailPage.tsx` (wired `cancellationsQuery`, `returnsQuery`, `<OrderCancellationsSection />`, and `<OrderReturnsSummarySection />`).
  - `apps/merchant-dashboard/src/features/returns/api/returns-api.ts` (`listOrderCancellations`, `cancelMerchantOrder`, `approveCancellation`, `rejectCancellation`, `listReturns`, `getReturnDetail`, `approveReturnRequest`, `rejectReturnRequest`, `getReturnEvidenceDownloadUrl`, `initiateReturnEvidenceUpload`, `completeReturnEvidenceUpload`, `uploadReturnEvidenceToStorage` with `withCredentials = false` presigned POST helper).
  - `apps/merchant-dashboard/src/features/returns/returns-format.ts` (status/evidence badge meta, return/cancellation reason validation `1–500` rejecting control/BiDi chars, 10 MiB `.jpg`/`.jpeg`/`.png`/`.pdf` extension-to-MIME check, RTO `rto:<shipmentId>:<invoiceId>` parser, HTTPS/loopback signed evidence URL guard).
  - `apps/merchant-dashboard/src/features/returns/components/*`: `ReturnStatusBadges.tsx`, `OrderCancellationsSection.tsx` (pre-pack partial/full merchant cancel modal + post-pack `PENDING_REVIEW` approve/reject modal with `Idempotency-Key` & network/5xx uncertain-outcome lock), `OrderReturnsSummarySection.tsx`, `ReturnReviewDialog.tsx`, `ReturnEvidenceSection.tsx` (strict `APPROVED`-only inline image preview & fresh 5-minute signed download URLs, `PENDING_SCAN` amber block & `REJECTED` red block with zero download/preview actions, merchant upload via presigned POST + `/complete`).
  - `apps/merchant-dashboard/src/features/returns/pages/{ReturnsPage,ReturnDetailPage}.tsx` & `apps/merchant-dashboard/src/app/routing/AppRouter.tsx` (lazy routes `/returns` and `/returns/:returnId` behind `RequireRoutePermission routeId="returns"`).
  - `apps/merchant-dashboard/src/__tests__/cancellations-returns-9e2.test.tsx`, extended `apps/merchant-dashboard/e2e/orders-e2e-helpers.mjs` (`withClamAv`, `withRazorpay`, shared shopper/Razorpay/delivery/evidence helpers), and `apps/merchant-dashboard/e2e/verify-9e2.mjs`.
- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed (`prettier --check .`).
  - `pnpm -r peers check`: Passed.
  - `pnpm -r typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`370/370` across `83` test files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 112/25`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 598.74 kB` / `182.98 kB` gzip, lazy `ReturnsPage 6.85 kB` / `2.59 kB` gzip, `ReturnDetailPage 18.64 kB` / `5.58 kB` gzip, `OrderDetailPage 88.28 kB` / `21.86 kB` gzip).
  - `pnpm audit --audit-level=high`: Exit `0` (`1 low | 1 moderate`).
  - **Backend Verification:** Spotless & Checkstyle `0` violations, **`16/16`** targeted tests across `ReturnEvidenceSecurityAndClamAvIntegrationTest` (`2/2`, real ClamAV 1.5.5 + RBAC matrix), `FulfilmentLifecycleAndConcurrencyIntegrationTest` (`12/12`), and `ModuleArchitectureTests` (`2/2`), plus `pnpm openapi:check` (`OpenApiContractSyncTest` `1/1`, zero drift), and `git diff --check` clean.
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9e2.mjs` -> `LIVE_9E2_CANCELLATIONS_RETURNS_EVIDENCE_OK`, `docs/evidence/phase-9e/9e2-cancellations-returns-verification.json`):**
  - Verified against disposable PostgreSQL, Redis, MinIO (`pgsty/silo`), live **ClamAV 1.5.5** (`clamav/clamav:1.5.5-debian13-slim`), mock Razorpay gateway (`LIVE` mode + ephemeral `COMMERCEOS_PAYMENTS_KEK_KEY`), packaged Spring Boot JAR, and Vite production bundle.
  - **Journey B (Prepaid Recovery & Post-Pack Review):** Captured prepaid order (`ordPrepaid`) merchant pre-pack cancel created durable `refunds` recovery obligation (`financialRecoveryPending = true`, order `CANCELLED`); packed COD orders entered `PENDING_REVIEW` upon shopper post-pack cancel and cleanly transitioned to `APPLIED`/`CANCELLED` on approve (`Idempotency-Key`) and `REJECTED` (staying `PROCESSING`) on reject.
  - **Journey E (Returns & Real ClamAV 1.5.5 Malware Scanning):** Clean 1x1 PNG scanned clean (`204` -> `APPROVED`, inline image preview `naturalWidth > 0`, downloaded MinIO signed URL bytes equaled original PNG); 68-byte EICAR signature quarantined/rejected by real ClamAV (`409` -> `REJECTED`, download/preview permanently hidden); initiated third file stayed `PENDING_SCAN` (download/preview hidden); zero `quarantine/` keys leaked in DOM; return #1 approved & return #2 rejected via UI modals.
  - **RBAC, Cross-Tenant & Responsive/Axe:** `CATALOG` `403` on `/merchant/returns`, `/merchant/returns/{id}`, `/merchant/orders/{id}/cancellation-requests`; `FULFILMENT` read returns (`200`), made zero `cancellation-requests` calls, saw `Approved evidence is hidden...` and failed `403` on approve/evidence download/cancel-approve; `FINANCE` downloaded clean evidence (`200`) and failed `403` on return/cancel approve; cross-tenant probe to Loomcraft return returned `404`; multi-workspace switch `Kitroom -> Loomcraft` isolated tenant returns cleanly; **`4/4` 5-tag `axe-core` states (`0` violations)** across `wcag2a`/`wcag2aa`/`wcag21a`/`wcag21aa`/`wcag22aa`; **`8/8` widths (`320..1920`) `0` overflow**; `webStorageLen === 0`; `0` console/page errors; all `5` `docs/evidence/phase-9e/9e2-*.png` screenshots visually inspected; persistent Compose DB untouched (`V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `orders=0`, `stockRows=13`, `onHand=135`).

### Acceptance Criteria E26–E60 & Journeys B, E

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| E26–E34 | PASS | Pre-pack & post-pack cancellation UI on `OrderDetailPage` (`OrderCancellationsSection`), partial/full quantity cap matching backend, `Idempotency-Key`, uncertain-outcome resubmit lock, captured prepaid durable `refunds` obligation verified (`Journey B`), `FULFILMENT` restricted from `/cancellation-requests`. |
| E35–E46 | PASS | Lazy `/returns` queue & `/returns/:returnId` (`ReturnsPage`, `ReturnDetailPage`) behind `RequireRoutePermission`, status/customer-vs-RTO/search filters, order-linked `OrderReturnsSummarySection`, return approve/reject audit modals (`1–500` NFC reason validation). |
| E47–E60 | PASS | Real ClamAV 1.5.5 evidence pipeline (`APPROVED` byte-verified 5-minute signed MinIO download & inline preview vs `PENDING_SCAN` & `REJECTED` disabled states, zero `quarantineKey` leakage, `withCredentials=false` S3 POST), 5-role RBAC + cross-tenant `404` & workspace isolation (`LIVE_9E2_CANCELLATIONS_RETURNS_EVIDENCE_OK`), `4/4` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, `370/370` Vitest, `16/16` backend integration tests, `0` persistent DB mutations. |

### Honest 9E.2 Boundaries & Preserved Open Gates

- **Honest Boundaries (9E.2):** Physical return receipt (`ORDER_FULFIL_SHIP`), inspection with `RESTOCKABLE`/`QUARANTINE` disposition, customized-item restock restriction enforcement, RTO-to-return receipt continuity, and equal-price replacement exchanges remain deferred to **`9E.3`**. Manual refund execution (`ORDER_VIEW`/`REFUND_INITIATE`, ₹5,000 MFA), GST credit notes, and merchant coupons/analytics remain deferred to **`9E.4`–`9E.5`**.
- **Database Upgrade Classification:** `DATABASE_UPGRADE_NOT_APPLICABLE` (zero Flyway migrations added; schema remains `V061`, `61/61` applied, `80` `FORCE RLS`).
- **Preserved External / Manual Gates:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, and guest lost-response recovery.
- **Status:** **9E.2 Complete & CI-Verified (`bb9d310` / CI `51806611105` `5/5` Passed).**

---

## 9E.3 — Physical Return Receipt, Inspection, Restock/Quarantine Disposition, RTO Continuity & Equal-Price Replacement Exchanges

- **Scope:** Implemented Phase 9E.3 physical return intake, inspection with atomic `RESTOCKABLE` / `QUARANTINE` disposition, customized-item quarantine enforcement, RTO-to-return continuity across `OrderDetailPage` and `ReturnDetailPage`, and equal-price replacement exchanges (including zero-total replacement orders and `STOCK_UNAVAILABLE_REFUND_FALLBACK` handling) cleanly atop the existing Phase 7C backend contracts with **zero backend Java or Flyway changes** (`V061`, `61/61` applied, `80` `FORCE RLS`).
- **API Client & Frontend Modules Added / Updated:**
  - `packages/api-client/src/index.ts`: re-exported `InspectReturnRequest`, `ReceiveReturnRequest`, `StockLocationListResponse`, `StockLocationResponse`.
  - `apps/merchant-dashboard/src/lib/query/query-keys.ts`: added `orderExchanges`, `exchanges`, and `stockLocations` scoped under `merchantQueryKeys.tenant(tenantId)`.
  - `apps/merchant-dashboard/src/features/returns/api/returns-api.ts`: added `listStockLocations`, `receiveReturnItem`, `inspectReturnItem`, `createReplacementExchange`, `listMerchantExchanges`, and `getMerchantExchange`.
  - `apps/merchant-dashboard/src/features/returns/returns-format.ts` & `components/ReturnStatusBadges.tsx`: added `EXCHANGE_STATUS_META`, `getExchangeStatusMeta`, `getRemainingToReceiveQty`, `getRemainingToInspectQty`, `validateInspectionDisposition` (blocking `restockQuantity > 0` whenever customization add-ons are present), `computeExchangeTargetUnitPricePaise`, and `<ExchangeStatusBadge />`.
  - `apps/merchant-dashboard/src/features/returns/components/ReturnReceiptDialog.tsx`: `ORDER_FULFIL_SHIP` intake modal with active workspace stock locations, `operationKey` submission, network/5xx uncertain-outcome resubmit lock, and intake boundary banner preserving sellable stock until inspection.
  - `apps/merchant-dashboard/src/features/returns/components/ReturnInspectionDialog.tsx`: `INVENTORY_FULFILMENT_ADJUST` modal supporting split `RESTOCKABLE` / `QUARANTINE` disposition, locking and disabling `Restockable quantity` at `0` for customized items (`orderLine.addons.length > 0`), `operationKey` submission, uncertain-outcome lock, and cross-cache invalidation across `inventory`, `returns`, and `exchanges`.
  - `apps/merchant-dashboard/src/features/returns/components/ReplacementExchangeDialog.tsx`: `ORDER_CANCEL_APPROVE` dialog allowing target SKU selection (using derived `defaultAddonInputs` + `addonOverrides` without `setState` in effects), frontend equal-price validation (`originalUnitPricePaise === targetUnitPricePaise`), `Idempotency-Key` header forwarding, `REPLACEMENT_CREATED` navigation to `/orders/:replacementOrderId`, and `STOCK_UNAVAILABLE_REFUND_FALLBACK` HTTP 200 recovery alert without fabricating refund execution buttons.
  - `apps/merchant-dashboard/src/features/returns/components/OrderReturnsSummarySection.tsx`, `apps/merchant-dashboard/src/features/orders/pages/OrderDetailPage.tsx`, & `apps/merchant-dashboard/src/features/returns/pages/ReturnDetailPage.tsx`: surfaced linked exchanges, replacement origin alerts on ₹0.00 replacement orders, RTO return summary invalidation on physical RTO receipt (`orderReturns`, `returns`, `exchanges`), and strict permission-gating (`listMerchantExchanges` gated exclusively behind `ORDER_VIEW` so `FULFILMENT` triggers zero `/merchant/exchanges` requests).
  - `apps/merchant-dashboard/src/__tests__/return-inspection-exchange-9e3.test.tsx` & `apps/merchant-dashboard/e2e/verify-9e3.mjs`.
- **Consolidated Verification (After Final Code Edit):**
  - `pnpm format:check`: Passed (`prettier --check` clean after updating docs).
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`373/373` across `84` test files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 115/26`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index.js 598.93 kB` / `183.04 kB` gzip, lazy `ReturnDetailPage 43.94 kB` / `11.35 kB` gzip, `OrderDetailPage 90.35 kB` / `22.35 kB` gzip).
  - `pnpm audit --audit-level=high`: Exit `0` (`2 vulnerabilities found` — `1 low | 1 moderate`, zero high/critical).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest` `1/1`, zero contract drift).
  - **Focused Backend Verification:** Spotless (`890` Java + `7` format files) clean, Checkstyle `0` violations, **`30/30` tests across `8` Surefire suites** (`CustomerAccountAndDirectoryIntegrationTest` `3`, `FulfilmentLifecycleAndConcurrencyIntegrationTest` `12`, `ReturnEvidenceSecurityAndClamAvIntegrationTest` `2`, `ShipmentExceptionsRtoAndFallbackIntegrationTest` `2`, `ModuleArchitectureTests` `2`, `OpenApiContractSyncTest` `1`, `OrderApiAndIdempotencyIntegrationTest` `5`, `OrderExchangeIntegrationTest` `3`).
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9e3.mjs` -> `LIVE_9E3_RETURN_INSPECTION_EXCHANGE_OK`, `docs/evidence/phase-9e/9e3-return-inspection-verification.json`):**
  - Prepared equal-price active targets (`KR-MTSJ-L`, `KR-MTSJ-SLATE-M` aligned via `If-Match` `PATCH` to `KR-MTSJ-M` unit price since SKU creation `POST` enforces fail-closed `FailClosedEntitlementChecker` quota verification), and exercised packaged backend + Vite production build against disposable PostgreSQL, Redis, and MinIO.
  - **Receipt Intake Boundary & Split Disposition (`Journeys F, G`):** `FULFILMENT` loaded `/returns/:id` with zero `/merchant/exchanges` API calls and zero exchange CTAs; recording physical receipt (qty 2) left inventory untouched (`onHand 97 -> 97`, `quarantine 0 -> 0`); split inspection (`1` restockable + `1` quarantine) atomically incremented sellable `onHand` `97 -> 98` and `quarantine` `0 -> 1` and transitioned return status to `RESOLUTION_PENDING`.
  - **Customized Quarantine Enforcement (`Journey F`):** Direct backend `/inspect` with `restockQuantity=1` on customized `KR-ATKT-M` (`print_number="07"`) rejected with `409`; UI inspection dialog locked and disabled `Restockable quantity` at `0`, moving qty `1` cleanly into `quarantine` (`0 -> 1`, `onHand` unchanged at `98`).
  - **RTO Continuity (`Journey D`):** Dispatched COD order `ORD-2026-00004` (`KR-ATKT-M`, non-customized) transitioned via `Initiate RTO` -> `Confirm physical RTO receipt` -> immediate `Received` + `RTO` row appeared on `OrderDetailPage` without page reload -> `Open return` -> restock disposition (`1`) transitioned RTO return to `RESOLUTION_PENDING`.
  - **Equal-Price Exchange & Fallback (`Journey C`):** `MANAGER` created an equal-price replacement exchange on `retStdId` producing ₹0.00 order `ORD-2026-00005` (`allocated 0 -> 2`), navigable from both the success modal and `"Resolution & replacement exchanges"` card (showing replacement origin alert on `/orders/:id`); on `retFallId` with `0` available target stock on `KR-MTSJ-SLATE-M`, backend returned HTTP `200` `STOCK_UNAVAILABLE_REFUND_FALLBACK` (`refundFallbackPending = true`) surfaced as an explicit warning without fake refund triggers.
  - **RBAC, Cross-Tenant, A11y & Responsive QA:** `FULFILMENT` denied `403` on `POST /exchange` and `GET /merchant/exchanges`; `FINANCE` saw zero receipt/inspect/exchange controls and denied `403` on `/receive`; `CATALOG` denied `403` on `/merchant/stock-locations` and `/merchant/exchanges`; **`4/4` 5-tag `axe-core` states (`0` violations)** across `wcag2a`/`wcag2aa`/`wcag21a`/`wcag21aa`/`wcag22aa`; **`8/8` responsive widths (`320..1920`) `0` overflow**; `webStorageLength === 0`; `0` console/page errors; visually inspected all `8` `docs/evidence/phase-9e/9e3-*.png` captures; persistent Compose PG untouched (`V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `orders=0`, `stockRows=13`, `onHand=135`, `audit=83`).

### Acceptance Criteria E61–E102 & Journeys C, D, F, G

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| E61–E72 | PASS | Physical intake modal (`ReturnReceiptDialog`, `ORDER_FULFIL_SHIP`), active workspace stock location selector, `operationKey` idempotency, uncertain-outcome lock, verified zero sellable stock change upon receipt (`97 -> 97`), `FINANCE`/`CATALOG` `403` denial (`LIVE_9E3_RETURN_INSPECTION_EXCHANGE_OK`). |
| E73–E84 | PASS | Split `RESTOCKABLE`/`QUARANTINE` inspection modal (`ReturnInspectionDialog`, `INVENTORY_FULFILMENT_ADJUST`), customized add-on quarantine lock (`restockQuantity = 0` disabled + `409` backend check), atomic `+1/+1` stock & `quarantine` updates, `RESOLUTION_PENDING` transition, `FULFILMENT` `0` calls to `/merchant/exchanges`. |
| E85–E94 | PASS | Equal-price replacement exchange (`ReplacementExchangeDialog`, `ORDER_CANCEL_APPROVE`, `Idempotency-Key`), ₹0.00 replacement order creation (`ORD-2026-00005`, `+2` fresh allocation), return-origin & order-resolution linking (`ReturnDetailPage`, `OrderDetailPage`), and HTTP `200` `STOCK_UNAVAILABLE_REFUND_FALLBACK` graceful handling. |
| E95–E102 | PASS | Journey `D` RTO continuity (`ORD-2026-00004` instant `RTO`/`Received` row + `Open return` + QC inspection), Vitest (`373/373` across `84` files), focused backend (`30/30` across `8` suites), `4/4` 5-tag `axe-core` `0` violations, `8/8` responsive widths `0` overflow, `8/8` visually inspected PNG captures, `0` persistent DB mutations. |

### Honest 9E.3 Boundaries & Preserved Open Gates

- **Honest Boundaries (9E.3):** Manual refund execution (`ORDER_VIEW` + `REFUND_INITIATE`, ₹5,000 MFA step-up threshold), partial/cumulative refunds, COD refunds, GST credit note generation & sequential credit-note downloads, and merchant coupons/analytics remain deferred to **`9E.4`–`9E.5`**. SKU creation in live setup respects fail-closed `FailClosedEntitlementChecker` until Phase `10D`/`10E` billing entitlements.
- **Database Upgrade Classification:** `DATABASE_UPGRADE_NOT_APPLICABLE` (zero Flyway migrations added; schema remains `V061`, `61/61` applied, `80` `FORCE RLS`).
- **Preserved External / Manual Gates:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP statutory sufficiency reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, and guest lost-response recovery.
- **Status:** **9E.3 Complete & CI-Verified (`3c41147` / CI `51813596887` `5/5` Passed).**

---

## 9E.4 — Cumulative Refunds, Prepaid & Offline COD Refunds, ₹5,000 Step-Up MFA & GST Credit Notes

- **Scope:** Connected the Phase 6C/6D/7A/7C backend refund and credit note engines directly into `OrderDetailPage` (plus linked hash navigation from `ReturnDetailPage` and updated copy on `ReconciliationPage` and `OrderLifecyclesSection`) with **zero backend Java or Flyway changes** (`V061`, `61/61` applied, `80` `FORCE RLS`).
- **API Client & Frontend Modules Added / Updated:**
  - `packages/api-client/src/index.ts`: re-exported `InitiateOrderRefundRequest`, `InitiateRefundLineRequest`, `MerchantRefundDetailResponse`, `MerchantRefundItemView`, `OrderRefundItemCapacityView`, `OrderRefundSummaryResponse`.
  - `apps/merchant-dashboard/src/lib/query/query-keys.ts`: added `orderRefunds` and `orderCreditNotes` scoped under `merchantQueryKeys.tenant(tenantId)`.
  - `apps/merchant-dashboard/src/features/orders/api/refunds-api.ts`: added `getOrderRefundSummary`, `getRefundDetail`, `initiateOrderRefund`, `executePendingGatewayRefund`, `reconcileRefundCreditNotes`, `listOrderCreditNotes`, `getCreditNoteById`.
  - `apps/merchant-dashboard/src/features/orders/refund-format.ts` & `components/RefundStatusBadge.tsx`: exact ₹5,000.00 threshold (`REFUND_STEP_UP_THRESHOLD_PAISE = 500_000`), status/channel/source/uncertainty metadata, safe integer-paise math, reason & offline payout reference validation, and uncertain-failure guards.
  - `apps/merchant-dashboard/src/features/orders/components/RefundRequestDialog.tsx`: supports all four backend refund modes (`RETURN_OBLIGATION` incl. `STOCK_UNAVAILABLE_REFUND_FALLBACK`, `CANCELLATION_REQUEST`, `LINE_ITEMS` w/ shipping & COD fee, `ORDER_ADJUSTMENT`), mandatory cumulative balance header (`Original paid`, `Succeeded refunded`, `Pending commitments`, `Remaining refundable`), offline COD channel + required `Payout ref (UTR / UPI)`, proactive + reactive `MFA_STEP_UP_REQUIRED` replay via `useStepUp()` preserving exact `Idempotency-Key`, uncertain-outcome resubmit lock, and `captureRequestScope` / `isScopeCurrent` / `beginPendingMutation` workspace fencing.
  - `apps/merchant-dashboard/src/features/orders/components/OrderRefundsSection.tsx` & `CreditNotesSection.tsx`: authoritative cumulative KPI cards (`Total committed (incl. pending)` clarified), per-item capacity table, `Execute gateway refund` (`REQUESTED` + `PENDING_CLAIM`), `Reconcile credit notes` (`SUCCEEDED` + `NONE`), original immutable invoice balance table, credit notes list, and fresh 5-minute signed PDF downloads without storing URLs.
  - Wired into `OrderDetailPage.tsx`, `ReturnDetailPage.tsx`, `OrderReturnsSummarySection.tsx`, `ReconciliationPage.tsx`, and `OrderLifecyclesSection.tsx` (removed stale `"Phase 9E"` placeholder copy).
  - `apps/merchant-dashboard/src/__tests__/refund-credit-notes-9e4.test.tsx` & `apps/merchant-dashboard/e2e/verify-9e4.mjs`.
- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed (`prettier --check .`).
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`377/377` across `85` test files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 119/27`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index-Cntm1lfo.js 599.02 kB` / `183.06 kB` gzip, lazy `OrderDetailPage-Dv5jUmQH.js 130.49 kB` / `31.25 kB` gzip, `ReturnDetailPage-CuZAEezJ.js 44.09 kB` / `11.35 kB` gzip).
  - `pnpm audit --audit-level=high`: Exit `0` (`2 vulnerabilities found` — zero high/critical).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest` `1/1`, zero contract drift).
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9e4.mjs` -> `LIVE_9E4_REFUNDS_CREDIT_NOTES_MFA_OK`, `docs/evidence/phase-9e/9e4-refunds-verification.json`):**
  - **Order A (Journeys I, K, J, Credit Note PDF):** `fundingCeiling = 665800` paise (`₹6,658.00`). Refund #1 (`₹1,000.00`, below threshold) succeeded with expired MFA. Direct API `₹5,000.00` probe returned `403 MFA_STEP_UP_REQUIRED`; UI `₹5,000.00` exact boundary triggered the real TOTP step-up MFA dialog (`Verify your identity`) and completed cleanly. Two competing concurrent requests for the remaining `65800` paise returned `[200, 409]`, finalizing `committed = 665800`, `remaining = 0`. `3` sequential GST credit notes totaled `665800` paise (`remainingCreditable = 0`) and signed PDF bytes began with `%PDF-`.
  - **Order B (Journey H — Return -> Refund):** Inventory unchanged across refund execution (`onHand 97 -> 97`, `quarantine 0 -> 0`).
  - **Order C (Journey M — Exchange Fallback):** `STOCK_UNAVAILABLE_REFUND_FALLBACK` resolved via `RETURN_OBLIGATION` refund mode.
  - **Order D (Journey L — COD Offline Refund):** Disabled while `DUE`, enabled after `COLLECTED`, offline `BANK_TRANSFER` (`UTR-9E4-COD-...`) succeeded while COD stayed `COLLECTED` independently.
  - **RBAC, Isolation, A11y & Responsive QA:** `FULFILMENT` made zero `/refunds` or `/credit-notes` UI requests and failed `[403, 403, 403]` on direct API probes; `Loomcraft` cross-tenant probes returned `[404, 404]`; **`3/3` 5-tag `axe-core` states (`0` violations)**; **`8/8` responsive widths (`320..1920`) `0` overflow**; `webStorageLength === 0`; `5/5` inspected `docs/evidence/phase-9e/9e4-*.png` screenshots (TOTP dialog captured without any secret/QR); persistent Compose PG untouched (`V061`, `61`, `80` `FORCE RLS`, `orders=0`, `stockRows=13`, `onHand=135`, `audit=83`).

### Acceptance Criteria E103–E146 & Journeys H–M

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| E103–E112 | PASS | Authorized `OrderRefundsSection` (`ORDER_VIEW`), cumulative balance context (`Original paid`, `Succeeded refunded`, `Total committed (incl. pending)`, `Remaining refundable`), exact paise validation, excess refund rejected without clamping, line-item & fee allocation table. |
| E113–E119 | PASS | Partial prepaid refunds (`₹1,000.00` + `₹5,000.00` + `₹658.00`), uncertain-outcome resubmit lock (`refund-credit-notes-9e4.test.tsx`), offline COD `BANK_TRANSFER`/`UPI_PAYOUT` w/ required `Payout ref (UTR / UPI)`, COD lifecycle stayed `COLLECTED` independently (`Journey L`). |
| E120–E125 | PASS | Below-threshold (`₹1,000.00`) bypassed MFA; exact `₹5,000.00` (`500_000` paise) blocked by `403 MFA_STEP_UP_REQUIRED` and passed real TOTP `Verify your identity` flow (`Journey K`), preserving `Idempotency-Key` and workspace fencing. |
| E126–E129 | PASS | Real PostgreSQL competing race `[200, 409]` enforced funding ceiling (`Journey J`), duplicate-submit ref lock, uncertain 5xx lock, zero duplicate effective operations. |
| E130–E136 | PASS | `3` sequential credit notes reconciled `₹6,658.00 = ₹6,658.00` against immutable `INV-MAIN-00001`, real `%PDF-` download, `FULFILMENT` `403` and `Loomcraft` `404` rejections. |
| E137–E146 | PASS | Return (`Journey H`, inventory unchanged `97 -> 97`), cancellation mode wired, exchange fallback (`Journey M`), `FULFILMENT` `[403, 403, 403]`, `3/3` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, `377/377` Vitest, persistent PG untouched. |

### Honest 9E.4 Boundaries & Preserved Open Gates

- **Honest Boundaries (9E.4):** Verified against deterministic mock Razorpay server (`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`); CA/GST statutory credit-note review remains external. Coupon management (`/discounts`) belongs to `9E.5`.
- **Database Upgrade Classification:** `DATABASE_UPGRADE_NOT_APPLICABLE` (`V061`, `61/61`, `80` `FORCE RLS`).
- **Status:** **9E.4 Complete & CI-Verified (`e943559` / CI `51909947961` `5/5` Passed).**

---

## 9E.5 — Merchant Coupons, Promotion Scope Rules, IST Scheduling, Optimistic Concurrency & Usage Visibility

- **Scope:** Replaced the `/discounts` placeholder with lazy `DiscountsPage` (`/discounts`) and `CouponDetailPage` (`/discounts/:couponId`) behind `RequireRoutePermission routeId="discounts"` (`COUPON_MANAGE`), directly atop the existing Phase 5B backend (`MerchantCouponController`, `CouponService`, `CouponInputPolicy`) with **zero backend Java or Flyway changes** (`V061`, `61/61` applied, `80` `FORCE RLS`). Verified via code search across `apps/backend/src/main/java/com/commerceos/checkout` that `CouponService` does **not** use `FailClosedEntitlementChecker` (unlike catalog SKU creation `POST /variants`).
- **API Client & Frontend Modules Added / Updated:**
  - `packages/api-client/src/index.ts`: re-exported `CouponPageResponse`, `CouponResponse`, `CouponUsageSummaryResponse`, `CreateCouponRequest`, `PromotionRuleDto`, `UpdateCouponRequest`.
  - `apps/merchant-dashboard/src/lib/query/query-keys.ts`: added `discountDetail` scoped under `merchantQueryKeys.tenant(tenantId)`.
  - `apps/merchant-dashboard/src/app/routing/AppRouter.tsx`: excluded `"discounts"` from placeholder routes and mounted lazy `/discounts` & `/discounts/:couponId` behind `RequireRoutePermission routeId="discounts"`.
  - `apps/merchant-dashboard/src/features/discounts/api/coupons-api.ts`: `listCoupons`, `getCoupon`, `createCoupon`, and `updateCoupon` with required `If-Match` version header.
  - `apps/merchant-dashboard/src/features/discounts/coupon-format.ts`: mirrors `CouponInputPolicy.java` (code regex `^[A-Z0-9][A-Z0-9_-]{2,31}$`, exact integer bps conversion `parsePercentToBps` / `formatBpsToInput` / `formatBpsAsPercent`, explicit IST `UTC+05:30` `isoUtcToIstDateTimeInput` / `istDateTimeInputToIsoUtc`, `validatePromotionRulesClient`, derived schedule badge states `Scheduled` / `Expired`).
  - `apps/merchant-dashboard/src/features/discounts/components/CouponStatusBadge.tsx` & `CouponEditorDialog.tsx`: Create/Edit modal supporting `FIXED`, `PERCENTAGE`, and `FREE_SHIPPING`, IST `datetime-local`, `usageCap` / `perCustomerCap` (automatically locking `verifiedCustomerRequired: true`), product/collection include & exclude scope rules (`CATALOG_READ`-gated picker with UUID fallback), `ARCHIVED` read-only view, `412 PRECONDITION_FAILED` reload recovery banner, and workspace-switch mutation fencing.
  - `apps/merchant-dashboard/src/features/discounts/pages/DiscountsPage.tsx` & `CouponDetailPage.tsx`: code/status/type filters with cursor reset and mixed-case placeholder polish (`placeholder:normal-case`), authoritative counter cards (`Reserved (in-flight)`, `Redeemed (finalized)`, `Remaining ordinary cap`, `Overage redeemed`), rules display, lifecycle transitions (`Activate coupon`, `Move to draft`, `Archive coupon` via `ConfirmDialog`), and read-only historical archive preservation (no hard delete).
  - `apps/merchant-dashboard/src/__tests__/coupons-promotions-9e5.test.tsx` (`4/4` tests) & `apps/merchant-dashboard/e2e/verify-9e5.mjs`.
- **Real Contract Bug Caught & Fixed During Live E2E (`verify-9e5.mjs`):**
  - `CouponService.resolveNextCode` rejects **any** `PATCH /merchant/coupons/{id}` payload that includes `code` when `current.status() != CouponStatus.DRAFT` — even when unchanged. Fixed `CouponEditorDialog.tsx` to disable the `Coupon code` field on non-`DRAFT` coupons (`"Active coupon codes cannot be renamed; archive instead."`) and omit `code` from `UpdateCouponRequest` unless `coupon.status === "DRAFT" && codeCheck.code !== coupon.normalizedCode`. Added regression assertion in `coupons-promotions-9e5.test.tsx`.
- **Consolidated Verification (After Final Edit):**
  - `pnpm format:check`: Passed (`prettier --check .`).
  - `pnpm -r peers check`: Passed.
  - `pnpm typecheck`: `6/6` projects passed.
  - `pnpm lint`: `0` errors / `0` warnings.
  - `pnpm -r --workspace-concurrency=1 test`: **`381/381` across `86` test files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 123/28`, `platform-admin 1/1`, `storefront 237/54`).
  - `pnpm build`: **`6/6` builds passed** (merchant `index-DIKoBtoU.js 600.14 kB` / `183.31 kB` gzip, `DiscountsPage-BQUGODka.js 10.00 kB` / `3.61 kB` gzip, `CouponDetailPage-hQcay-Se.js 9.35 kB` / `2.83 kB` gzip, `CouponStatusBadge-DnMHohDY.js 19.89 kB` / `6.27 kB` gzip).
  - `pnpm audit --audit-level=high`: Exit `0` (`2 vulnerabilities found` — `1 low | 1 moderate`, zero high/critical).
  - `pnpm openapi:check`: Passed (`OpenApiContractSyncTest` `1/1`, zero contract drift).
  - `git diff --check`: Clean.
- **Live Disposable Acceptance (`apps/merchant-dashboard/e2e/verify-9e5.mjs` -> `LIVE_9E5_COUPONS_PROMOTIONS_OK`, `docs/evidence/phase-9e/9e5-coupons-verification.json`):**
  - Created `ACTIVE` fixed coupon (`WLCM0B71`, `₹200.00` off, min `₹1,000.00`, global cap `1`, per-customer cap `1`, verified shoppers locked) and `DRAFT` percentage coupon (`PCT0B71`, `10%`, max `₹500.00`) via UI.
  - Verified duplicate coupon code `409`, stale `If-Match: "999"` `412`, real storefront checkout redemption via `PUT /api/v1/cart/coupon` (`{ couponCode }`) -> `/api/v1/checkout/quote` -> `/api/v1/checkout/orders` producing exact `orders.discount_paise = 20000` (`₹200.00`), second verified shopper cap-1 rejection (`409`), authoritative `CouponDetailPage` counter updates (`Redeemed (finalized): 1`, `Remaining ordinary cap: 0`, `Overage redeemed: 0`, `Reserved (in-flight): 0`), historical order discount immutability after editing coupon name (`20000 -> 20000`), and immutable `ARCHIVED` transition rejecting subsequent `PATCH` (`409`).
  - **RBAC, Cross-Tenant, A11y & Responsive QA:** `FINANCE` blocked from `/discounts` UI (`"Permission required"`) and `[403, 403]` on `GET`/`POST /merchant/coupons`; `Loomcraft` cross-tenant probe returned `404`; **`3/3` 5-tag `axe-core` states (`0` violations)** across `wcag2a`/`wcag2aa`/`wcag21a`/`wcag21aa`/`wcag22aa`; **`8/8` responsive widths (`320..1920`) `0` overflow**; `webStorageLength === 0`; `0` console/page errors; visually inspected all `4` `docs/evidence/phase-9e/9e5-*.png` captures; persistent Compose PG untouched (`V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `orders=0`, `stockRows=13`, `onHand=135`, `audit=83`).

### Acceptance Criteria E147–E183 & Journeys N–P

| Acceptance ID | Outcome | Evidence |
|---|---|---|
| E147–E159 | PASS | Lazy `/discounts` & `/discounts/:couponId` behind `RequireRoutePermission` (`COUPON_MANAGE`), `FIXED`/`PERCENTAGE`/`FREE_SHIPPING` creation, exact integer bps conversion, IST `UTC+05:30` scheduling, code validation & non-`DRAFT` code lock fix, duplicate code `409` rejection (`LIVE_9E5_COUPONS_PROMOTIONS_OK`). |
| E160–E170 | PASS | Product/collection scope rules (`CATALOG_READ`-gated picker w/ UUID fallback), `perCustomerCap` locking `verifiedCustomerRequired`, live checkout coupon redemption (`discount_paise = 20000`), cap-1 second-shopper rejection (`409`), `If-Match` `412` recovery, historical immutability after edit (`20000`) & archive (`409`). |
| E171–E183 | PASS | Authoritative counter cards (`Reserved`, `Redeemed`, `Remaining ordinary cap`, `Overage redeemed`), `FINANCE` `[403, 403]`, `Loomcraft` `404`, `3/3` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, `4/4` inspected PNGs, `381/381` Vitest, `6/6` builds, persistent PG untouched. |

### Honest 9E.5 Boundaries & Preserved Open Gates

- **Honest Boundaries (9E.5):** No hard delete exists for coupons (`ARCHIVED` preserves redemption history). `CouponService` enforces `COUPON_MANAGE` RBAC without `FailClosedEntitlementChecker`. Integrated cross-checkpoint post-purchase regression and Phase 9E formal closure remain in `9E.6`.
- **Database Upgrade Classification:** `DATABASE_UPGRADE_NOT_APPLICABLE` (`V061`, `61/61`, `80` `FORCE RLS`).
- **Status:** **9E.5 Complete & CI-Verified (`03daaca` / CI `51913136105` `5/5` Passed).**

---

## 9E.6 — Integrated Post-Purchase Regression, Financial Reconciliation, Security Matrix & Phase 9E Closure

- **Scope:** Closure checkpoint verifying cross-checkpoint integration across all Phase 9E workflows (`/customers`, `/customers/:customerId`, `/returns`, `/returns/:returnId`, `/orders/:orderId` cancellations/returns/exchanges/refunds/credit notes, and `/discounts`, `/discounts/:couponId`) with **zero backend Java or Flyway changes** (`DATABASE_UPGRADE_NOT_APPLICABLE`; `V061`, `61/61` applied, `80` `FORCE RLS`).
- **Integrated Closure Acceptance (`apps/merchant-dashboard/e2e/verify-9e6.mjs` -> `LIVE_9E6_POST_PURCHASE_CLOSURE_OK`, `docs/evidence/phase-9e/9e6-post-purchase-closure.json`):**
  - Executed one end-to-end order spanning every Phase 9E checkpoint: created `ACTIVE` coupon (`E6CL8745`, `₹200.00` off, cap `1`, verified shopper required) -> shopper prepaid checkout -> Razorpay test capture (`₹6,458.00`) -> dispatch + invoice (`INV-MAIN-00001`) -> shopper return (`qty 1`, `DEFECTIVE`) -> approve -> physical receipt (`onHand 38 | quarantine 0`) -> quarantine inspection (`onHand 38 | quarantine 1`) -> partial refund (`₹1,000.00`) -> GST credit note (`CN-MAIN-00001`, `%PDF-` magic verified) -> coupon archived -> verified historical `orders.discount_paise = 20000` stayed immutable and rendered live alongside return, refund, and credit note on `/orders/:orderId`.
  - Visually inspected both `docs/evidence/phase-9e/9e6-post-purchase-closure-desktop.png` and `9e6-post-purchase-closure-mobile.png`.
  - Verified **`4/4` five-tag `axe-core` states (`0` violations)** (`closure-order-detail-1440`, `closure-customers-1440`, `closure-returns-1440`, `closure-discounts-1440`), **`8/8` responsive widths (`320..1920`) `0` overflow**, `webStorageLength === 0`, `0` console/page errors.
- **Full 5-Role × 7-Endpoint RBAC Matrix & Cross-Tenant Isolation (`35/35` exact statuses + `5/5` `404`):**

| Role | `customers` | `privacy` | `returns` | `exchanges` | `refunds` | `creditNotes` | `coupons` |
|---|---|---|---|---|---|---|---|
| `OWNER` | `200` | `200` | `200` | `200` | `200` | `200` | `200` |
| `MANAGER` | `200` | `200` | `200` | `200` | `200` | `200` | `200` |
| `FINANCE` | `403` | `403` | `200` | `200` | `200` | `200` | `403` |
| `FULFILMENT` | `403` | `403` | `200` | `403` | `403` | `403` | `403` |
| `CATALOG` | `403` | `403` | `403` | `403` | `403` | `403` | `403` |

  - Cross-tenant `Loomcraft` probes against `Kitroom` resources returned **`404`** across all `5/5` resource types (`customer`, `returnReq`, `refund`, `creditNote`, `coupon`).
- **Financial, Inventory, Coupon & Audit SQL Reconciliation (20-Point Check):**
  - `orderDiscountPaise`: `20000` (exact & immutable after archive); `capturedPaise`: `645800`; `succeededRefundPaise`: `100000` (`<= capturedPaise`); `creditNoteCount`: `1` (`%PDF-`); `couponRedeemedCounter`: `1 === couponRedeemedRows: 1`; `couponReservedCounter`: `0`; `negativeStockRows`: `0`; `variantOnHand`: `38` (receipt preserved sellable stock); `variantQuarantine`: `1` (defective unit quarantined); `variantAllocated`: `0`; `auditEvents`: `120`.
- **Final Verification Gates (After All 9E.6 Edits):**
  - **Focused Backend Regression (`spotless:check checkstyle:check test`):** **`62/62` tests across `13` Surefire suites** (`0` failures, `0` errors) — `CouponConcurrencyAndExpiryIntegrationTest` (`6`), `CouponDomainAndGoldenVectorsUnitTests` (`4`), `CouponLifecycleAndApiIntegrationTest` (`12`), `CouponSecurityAndAuditClosureIntegrationTest` (`5`), `CreditNoteAllocationPolicyUnitTests` (`2`), `OrderCreditNoteAndReconciliationIntegrationTest` (`3`), `OrderExchangeIntegrationTest` (`3`), `MerchantRefundAndCodRefundIntegrationTest` (`4`), `PaymentRefundExecutionAndConcurrencyIntegrationTest` (`6`), `FulfilmentLifecycleAndConcurrencyIntegrationTest` (`12`), `ReturnEvidenceSecurityAndClamAvIntegrationTest` (`2`, real ClamAV 1.5.5), `ModuleArchitectureTests` (`2`), `OpenApiContractSyncTest` (`1`). (Remote CI executes the full backend `mvnw clean verify`.)
  - **Workspace Gates:** `prettier --check .` passed; `pnpm -r peers check` passed; `pnpm typecheck` `6/6`; `pnpm lint` `0/0`; `pnpm -r --workspace-concurrency=1 test` **`381/381` across `86` files** (`api-client 8/1`, `ui 5/1`, `validation 7/1`, `merchant-dashboard 123/28`, `platform-admin 1/1`, `storefront 237/54`); `pnpm build` **`6/6`** (`index-DIKoBtoU.js 600.14 kB / 183.31 kB gzip`); `pnpm audit --audit-level=high` exit `0` (`2 vulnerabilities found` — `1 low | 1 moderate`, zero high/critical); `pnpm openapi:check` (`OpenApiContractSyncTest 1/1`, zero drift); `git diff --check` clean.
  - **Persistent Compose PostgreSQL & Backups:** Untouched (`persistentBefore === persistentAfter`: `V061`, `61` migrations, `0` failed, `80` `FORCE RLS`, `orders=0`, `stockRows=13`, `onHand=135`, `audit=83`). External SQL backups preserved in `C:\Projects\commerceos-backups\` (`commerceos-pre-7d6-v055-20261216.sql` `1,001,642` bytes, `commerceos-pre-7e6-v059-20261217.sql` `537,525` bytes).

### Complete Phase 9E Checkpoint Matrix & Journeys A–U

| Checkpoint | Commit | Remote CI | Acceptance | Scope |
|---|---|---|---|---|
| 9E.1 | `8275c3c` | `51797498546` (`5/5`) | `E01`–`E25` (Journey `A`) | Customers directory, detail, indexed `customerId` orders filter, DPDP privacy queue |
| 9E.2 | `bb9d310` | `51806611105` (`5/5`) | `E26`–`E60` (Journeys `B`, `E`) | Pre/post-pack cancellations, returns workspace, real ClamAV 1.5.5 evidence |
| 9E.3 | `3c41147` | `51813596887` (`5/5`) | `E61`–`E102` (Journeys `C`, `D`, `F`, `G`) | Physical receipt, split QC/quarantine lock, RTO continuity, exchanges & fallback |
| 9E.4 | `e943559` | `51909947961` (`5/5`) | `E103`–`E146` (Journeys `H`–`M`) | Cumulative refunds, offline COD payout, ₹5,000 TOTP MFA, race `[200, 409]`, credit notes |
| 9E.5 | `03daaca` | `51913136105` (`5/5`) | `E147`–`E183` (Journeys `N`–`P`) | Coupons `/discounts`, scope rules, IST scheduling, `If-Match`, live redemption & archive |
| 9E.6 | `fe1843c` | `51916923548` (`5/5`*) | `E184`–`E207` (Journeys `Q`–`U`) | Integrated post-purchase order, 5×7 RBAC, cross-tenant `404`, SQL reconciliation, closure |

*\*`SCA, SBOM & Container Security` hit a transient Docker Hub `502 Bad Gateway` pulling `eclipse-temurin:21.0.13.1_2-jre-alpine-3.23` on attempt 1; `gh run rerun 51916923548 --failed` passed `5/5`.*

### Preserved External & Manual Open Gates

- `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST statutory & DPDP reviews, prod KMS/infra, `1 low | 1 moderate` npm advisories, field Core Web Vitals, Razorpay iframe a11y, guest lost-response recovery, and Phase `10D`/`10E` billing entitlements (`POST /variants` fail-closed; `CouponService` RBAC-only).
- **Database Upgrade Classification:** `DATABASE_UPGRADE_NOT_APPLICABLE` (`V061`, `61/61`, `80` `FORCE RLS`).
- **Status:** **`PHASE 9E COMPLETE — ENGINEERING VERIFIED` (`fe1843c` / CI `51916923548` `5/5` Passed; `6/6` commits, `30/30` CI jobs green).**
