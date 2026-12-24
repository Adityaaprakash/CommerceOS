# Phase 9B Report — Merchant Catalog Management (`9B.1`–`9B.3`)

- **Scope:** Checkpoints `9B.1` (product listing, filtering, pagination & status management), `9B.2` (product creation/editing, categories, attributes & variant matrix), and `9B.3` (customization add-ons, pricing configuration, validation & preview). Stops cleanly before `9B.4` (media upload/ClamAV), `9B.5` (collections, size guides & full publication flow), `9B.6`, and `9C`.
- **Starting Baseline:** Phase 9A closure commit **`ca308c1`** (`ca308c1ea771755031acc9276f0250a54e852915`), remote CI **`51350378127`** (`5/5` Passed).
- **Schema & Persistent Data:** **`NOT APPLICABLE — SCHEMA UNCHANGED`** (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables, `tenants=2`, `publishedProducts=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchantUsers=0`, `memberships=0`).
- **Backend Java Changes:** **Zero** — reused existing Phase 3 catalog controllers and security policies untouched.

---

## 1. Checkpoint Matrix (`9B.1`–`9B.3`)

| Checkpoint | Commit | Remote CI Run | Result | Key Evidence |
|---|---|---|---|---|
| **9B.1** — Product listing, status filters, loaded-page filter, keyset pagination, detail drawer & archive | `166e84e` (`166e84e9e1cb34abbb93149c1ba38b24c7d85798`) | [`51381052485`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51381052485) | **5/5 Passed** (Hygiene `0m10s`, OpenAPI `1m46s`, Frontend `1m52s`, Backend `17m5s`, SCA/SBOM/Trivy `3m34s`) | `LIVE_9B1_CATALOG_LIST_OK` (`9b1-catalog-list-verification.json`, `3/3` axe `0` total, `8/8` viewports `0` overflow, `ProductsListPage` `14.26 kB` + `DataTable` `16.05 kB`) |
| **9B.2** — Product editor, categories, attributes & variant matrix | Pending Commit | Pending Push | Locally Verified | `LIVE_9B2_PRODUCT_EDITOR_OK` (`9b2-product-editor-verification.json`, `302/302` Vitest [`66` files; `44/44` merchant], `6/6` builds, `5/5` axe `0` total, `8/8` viewports `0` overflow, `A11Y-FOCUS-SCROLL` passed, `ProductEditorPage` `51.44 kB` lazy chunk) |
| **9B.3** — Customization add-ons, pricing configuration & preview | Pending | Pending | Not started | — |

---

## 2. Backend-to-Frontend Catalog Contract Audit

| Capability | Authoritative Backend Contract | Storefront / Merchant Status |
|---|---|---|
| List products | `GET /api/v1/merchant/products?status&cursor&limit` (`CATALOG_READ`, `limit` `1..100`, default `20`, `ORDER BY created_at DESC, id DESC`; NO server `q`, `categoryId`, `collectionId`, custom `sort`, `totalCount`, prices, variant counts, stock, or thumbnails) | **9B.1**: Server-side `status` filter + keyset pagination stack + honest client-side filter scoped to loaded page only |
| Product detail / archive / edit / publish | `GET /{id}`, `POST /{id}/archive` (`If-Match`, `CATALOG_WRITE`), `POST /{id}` (create, `FailClosedEntitlementChecker` `403` until Phase 10E), `PATCH /{id}` (`If-Match`), `POST /{id}/publish` (`If-Match`; NO delete, NO unpublish) | **9B.1**: Detail `Drawer` + `Archive` with `If-Match` & `409`/`412` recovery. **9B.2**: `/products/new` & `/products/:id`. **9B.5**: Full publication workflow |
| Categories & assignments | `GET/POST /api/v1/merchant/categories`, `GET/PATCH /{id}` (`If-Match`), `GET/PUT /api/v1/merchant/products/{id}/categories` (`If-Match`, max `20`) | **9B.2** |
| Attributes & assignments | `GET/POST /api/v1/merchant/attributes`, `GET/PATCH /{id}` (`If-Match`), `POST /{id}/values`, `PATCH /{id}/values/{valueId}` (`If-Match`), `GET/PUT /api/v1/merchant/products/{id}/attributes` (`If-Match`, max `50`, non-variant-axis only) | **9B.2** |
| Variants & SKU matrix | `GET/POST /api/v1/merchant/products/{id}/variants`, `GET/PATCH /{variantId}` (`If-Match`; NO delete, NO bulk endpoint; SKU unique per tenant, option signature unique per product) | **9B.2** (`POST` gated by `FailClosedEntitlementChecker` until Phase 10E) |
| Generic add-ons & product bindings | `GET/POST /api/v1/merchant/addons` (`type`, `active`, `cursor`, `limit`), `GET/PATCH /{id}` (`If-Match`, `code`/`type` immutable), `GET/PUT /api/v1/merchant/products/{id}/addons` (`If-Match`, max `20`; `TEXT`/`NUMBER`/`OPTION_COMPONENT`; closed `TextCharacterClass`, no regexes) | **9B.3** (`POST` gated by `FailClosedEntitlementChecker` until Phase 10E) |

### Key Verified Production Security Finding (`FailClosedEntitlementChecker`)

`com.commerceos.platformops.internal.entitlement.FailClosedEntitlementChecker` intentionally fails closed (`403 FORBIDDEN`) on:
- `POST /api/v1/merchant/products` (`max_products`: `"Entitlement verification failed: quota limit cannot be verified"`)
- `POST /api/v1/merchant/products/{id}/variants` (`max_skus`)
- `POST /api/v1/merchant/addons` (`feature_addons_enabled`: `"Entitlement verification failed: feature access is not granted"`)

This invariant is enforced by `CatalogFailClosedEntitlementIntegrationTest` and `ExecutionProfileAndSpiTests` until Phase **10E** runtime `usage_counters` billing/entitlement enforcement. **CommerceOS Phase 9B preserves `FailClosedEntitlementChecker` untouched** and surfaces honest `403` entitlement messages in the UI.

---

## 3. Checkpoint 9B.1 Details

### Implemented
- `apps/merchant-dashboard/src/features/catalog/validation/catalog-money.ts` — exact `BigInt`-backed INR decimal string <-> integer paise parser/formatter (`parseInrToPaise`, `formatPaiseToInput`, `formatMinorInr`).
- `apps/merchant-dashboard/src/features/catalog/api/catalog-api.ts` — typed wrappers over `apiClient.request` (`listCatalogProducts`, `getCatalogProduct`, `archiveCatalogProduct`) reusing generated `@commerceos/api-client` DTOs, `X-Tenant-Id`, `If-Match`, and `AbortSignal`.
- `apps/merchant-dashboard/src/features/catalog/catalog-format.ts` & `components/ProductStatusBadge.tsx`.
- `apps/merchant-dashboard/src/features/catalog/components/ProductDetailDrawer.tsx` — read-only metadata drawer with `If-Match` `Archive` gated by `CATALOG_WRITE`.
- `apps/merchant-dashboard/src/features/catalog/pages/ProductsListPage.tsx` — lazy-loaded (`React.lazy`) `/products` page with server `status` filter, `10`/`20`/`50` page sizes, keyset cursor stack with invalid-cursor reset recovery, honest loaded-page text filter, `412 PRECONDITION_FAILED` reload recovery, `CATALOG_READ`-only hiding, and explicit notes reserving `9B.2`–`9B.5`.
- Fixed `DataTableToolbar` (`components/tables/DataTable.tsx`) mobile flex wrapping so the search input occupies a full clean row above dropdown filters at `390px`.

### Verification (`9B.1`)
- **Live Acceptance:** `LIVE_9B1_CATALOG_LIST_OK` (`docs/evidence/phase-9b/9b1-catalog-list-verification.json`) on disposable PostgreSQL clone + real Spring Boot JAR + isolated Redis DB `13` (`B00-ENTITLEMENT`, `B01-B04`, `B05-B07`, `B08`, `B09-B10` Page 1 `10` -> Page 2 `2` -> Page 1, `B11-B15`, `B16-B17` Kitroom `7` vs Loomcraft `5` `0` leakage, `B18-B20` `FULFILMENT` read-only UI hiding + `403` backend enforcement).
- **Axe & Responsive:** `3/3` states `0` critical / `0` serious / `0` total violations; `8/8` viewports (`320`–`1920`) `0` horizontal overflow; `0` unexpected console errors (`2` scoped intentional `403` security probes); `0` page errors.
- **Visual Evidence (`docs/evidence/phase-9b/`):** `9b1-products-desktop.png`, `9b1-products-draft-filter.png`, `9b1-product-detail-drawer.png`, `9b1-products-mobile.png` (all visually inspected; mobile toolbar defect caught and fixed).

---

## 4. Checkpoint 9B.2 Details

### Implemented
- Extended `apps/merchant-dashboard/src/features/catalog/api/catalog-api.ts` with typed product, variant, category, and attribute CRUD/replacement functions (`createCatalogProduct`, `updateCatalogProduct`, `listProductVariants`, `createProductVariant`, `updateProductVariant`, `listCatalogCategories`, `createCatalogCategory`, `updateCatalogCategory`, `getProductCategories`, `replaceProductCategories`, `listCatalogAttributes`, `createCatalogAttribute`, `updateCatalogAttribute`, `addCatalogAttributeValue`, `updateCatalogAttributeValue`, `getProductAttributes`, `replaceProductAttributes`).
- Added `validation/catalog-validation.ts` (`slugifyCatalogTitle`, `computeOptionSignature`, `buildVariantMatrix` capped at 50 combinations — caught and fixed `[.-_]` regex range bug to `[._-]` during unit testing).
- Added `ProductMetadataForm.tsx`, `CategoryManagerDialog.tsx`, `AttributeManagerDialog.tsx`, `ProductTaxonomyPanel.tsx`, `ProductVariantsSection.tsx` (single create/edit + matrix generator with honest partial-success summary), and lazy-loaded `ProductEditorPage.tsx` (`/products/new`, `/products/:productId`).
- Updated `ProductsListPage.tsx` (`Add product` CTA gated by `CATALOG_WRITE`, `Edit`/`View` links to `/products/:id`), `AppRouter.tsx` (lazy routes), `PagePrimitives.tsx` (`SurfaceCard` `headerAction` changed from `shrink-0` to `min-w-0 max-w-full` fixing `320px` wrapping), and `apps/merchant-dashboard/src/index.css` (`html { scroll-padding-top: calc(var(--cos-topbar-height) + 1rem); }` for WCAG 2.2 SC 2.4.11 focus-not-obscured under the sticky topbar).
- Preserved reserved honest tabs for Customization (`9B.3`), Media (`9B.4`), and Publish & Collections (`9B.5`) — zero fake upload/publish buttons.

### Entitlement Status Distinction (`POST /api/v1/merchant/products` & `POST /variants`)
1. **Frontend creation workflow:** Verified (form validation, auto-slug, dirty-state protection, `403` entitlement banner preserving input, no auto-retry).
2. **Backend entitlement rejection:** Verified live (`403 FORBIDDEN` under `FailClosedEntitlementChecker`).
3. **Isolated test entitlements:** Covered by existing Phase 3 backend integration suites (`TestCatalogEntitlementConfig`), not exercised in production-profile browser runtime.
4. **Production runtime creation:** **BLOCKED pending Phase 10E** runtime `usage_counters` billing/entitlement enforcement. Existing seeded products/variants remain readable and editable via `If-Match` `PATCH`.

### Verification (`9B.2`)
- **Consolidated Workspace Gates:** Prettier clean, peer check clean, TypeScript `6/6`, ESLint `0` errors/warnings, Vitest **`302/302`** across **`66`** files (`api-client 8`, `validation 7`, `ui 5`, `platform-admin 1`, `merchant-dashboard 44` across `8` files, `storefront 237` across `54` files), production builds **`6/6`** (`ProductEditorPage` `51.44 kB` / `14.09 kB` gzip), `pnpm audit --audit-level=high` (`1 low | 1 moderate`), `git diff --check` clean. *(OpenAPI contract unchanged; verified remotely on CI `51381052485` and pending `9B.2` push.)*
- **Live Acceptance:** `LIVE_9B2_PRODUCT_EDITOR_OK` (`docs/evidence/phase-9b/9b2-product-editor-verification.json`) on disposable PG clone + real Spring Boot JAR + isolated Redis DB `14`: `A11Y-FOCUS-SCROLL` (`Back to products` `top=123px >= headerBottom=60px`, `scroll-padding-top=76px`), `B23-B28` (`/products/new` fail-closed `403` entitlement notice), `B29-B34` (real `If-Match` `PATCH /products/{id}`), `B35-B41` (created category + generic non-jersey `Surface Finish` attribute + atomic `If-Match` assignments bumping product `v2 -> v4`), `B42-B48` (real `If-Match` `PATCH /variants/{id}` -> `₹1,499.50`), `B49-B50` (cross-tenant GET blocked `404`).
- **Axe & Responsive:** `5/5` states `0` critical / `0` serious / `0` total violations (including sticky-header `scroll-padding-top` focus-not-obscured check); `8/8` viewports (`320`–`1920`) `0` horizontal overflow; `0` unexpected console errors (`2` scoped security probes); `0` page errors.
- **Visual Evidence (`docs/evidence/phase-9b/`):** `9b2-product-new-entitlement.png`, `9b2-product-editor-details.png`, `9b2-product-taxonomy.png`, `9b2-product-variants.png`, `9b2-product-editor-mobile.png` (all visually inspected; cleared stale save banner on tab switch).
- **Interruption & Recovery Notes:** Previous session's `task-5227` was canceled mid-test on server restart after Prettier/peers/typecheck/ESLint passed; resumed cleanly on `166e84e`, added `scroll-padding-top` + `A11Y-FOCUS-SCROLL`, reran all frontend gates + `verify-9b2.mjs`.
