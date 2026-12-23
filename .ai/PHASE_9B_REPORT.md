# Phase 9B Report — Merchant Catalog Management (`9B.1`–`9B.3`)

- **Scope:** Checkpoints `9B.1` (product listing, filtering, pagination & status management), `9B.2` (product creation/editing, categories, attributes & variant matrix), and `9B.3` (customization add-ons, pricing configuration, validation & preview). Stops cleanly before `9B.4` (media upload/ClamAV), `9B.5` (collections, size guides & full publication flow), `9B.6`, and `9C`.
- **Starting Baseline:** Phase 9A closure commit **`ca308c1`** (`ca308c1ea771755031acc9276f0250a54e852915`), remote CI **`51350378127`** (`5/5` Passed).
- **Schema & Persistent Data:** **`NOT APPLICABLE — SCHEMA UNCHANGED`** (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables, `tenants=2`, `publishedProducts=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchantUsers=0`, `memberships=0`).
- **Backend Java Changes:** **Zero** — reused existing Phase 3 catalog controllers and security policies untouched.

---

## 1. Checkpoint Matrix (`9B.1`–`9B.3`)

| Checkpoint | Commit | Remote CI Run | Result | Key Evidence |
|---|---|---|---|---|
| **9B.1** — Product listing, status filters, loaded-page filter, keyset pagination, detail drawer & archive | Pending Commit | Pending Push | Locally Verified | `LIVE_9B1_CATALOG_LIST_OK` (`9b1-catalog-list-verification.json`, `3/3` axe `0` total, `8/8` viewports `0` overflow, `ProductsListPage` `26.31 kB` lazy chunk) |
| **9B.2** — Product editor, categories, attributes & variant matrix | Pending | Pending | Not started | — |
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
