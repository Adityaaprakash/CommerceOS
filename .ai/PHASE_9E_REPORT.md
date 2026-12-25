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
- **Status:** **9E.1 complete locally; ready for commit, push & remote CI (`5/5`). `9E.2` not started.**
