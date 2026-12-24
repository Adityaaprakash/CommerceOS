# Phase 9B Report — Merchant Catalog Management (`9B.1`–`9B.6` Complete)

- **Scope:** Complete Phase `9B` (`9B.1` product listing, filtering, pagination & archive; `9B.2` product editor, categories, attributes & variant matrix; `9B.3` customization add-ons, pricing & preview; `9B.4` media upload, processing, ordering & malware-scan feedback; `9B.5` collections, size guides, publishing & storefront sync; `9B.6` full catalog integration, unsaved-change protection, security/RBAC/entitlement regression & closure). Stops cleanly before Phase `9C`.
- **Starting Baseline:** Phase 9A closure commit **`ca308c1`** (`ca308c1ea771755031acc9276f0250a54e852915`), remote CI **`51350378127`** (`5/5` Passed).
- **Schema & Persistent Data:** **`NOT APPLICABLE — SCHEMA UNCHANGED`** (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables, `tenants=2`, `publishedProducts=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchantUsers=0`, `memberships=0`).
- **Backend Java Changes:** **Zero** — reused existing Phase 3 catalog controllers and security policies untouched.

---

## 1. Checkpoint Matrix (`9B.1`–`9B.6`)

| Checkpoint | Commit | Remote CI Run | Result | Key Evidence |
|---|---|---|---|---|
| **9B.1** — Product listing, status filters, loaded-page filter, keyset pagination, detail drawer & archive | `166e84e` (`166e84e9e1cb34abbb93149c1ba38b24c7d85798`) | [`51381052485`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51381052485) | **5/5 Passed** (Hygiene `0m10s`, OpenAPI `1m46s`, Frontend `1m52s`, Backend `17m5s`, SCA/SBOM/Trivy `3m34s`) | `LIVE_9B1_CATALOG_LIST_OK` (`9b1-catalog-list-verification.json`, `3/3` axe `0` total, `8/8` viewports `0` overflow, `ProductsListPage` `14.26 kB` + `DataTable` `16.05 kB`) |
| **9B.2** — Product editor, categories, attributes & variant matrix | `669dfb8` (`669dfb8f1160290242fc6d934c59dd3e0833ebbc`) | [`51525953418`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51525953418) | **5/5 Passed** (Hygiene `0m8s`, OpenAPI `1m46s`, Frontend `1m53s`, Backend `17m42s`, SCA/SBOM/Trivy `3m16s`) | `LIVE_9B2_PRODUCT_EDITOR_OK` (`9b2-product-editor-verification.json`, `302/302` Vitest [`66` files; `44/44` merchant], `6/6` builds, `5/5` axe `0` total, `8/8` viewports `0` overflow, `A11Y-FOCUS-SCROLL` passed, `ProductEditorPage` `51.44 kB` lazy chunk) |
| **9B.3** — Customization add-ons, pricing configuration & preview | `49c7a32` (`49c7a320cceacdfd341e0ebe7b8a15efb0171eea`) | [`51531971847`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51531971847) | **5/5 Passed** (Hygiene `0m10s`, OpenAPI `1m27s`, Frontend `1m52s`, Backend `19m18s`, SCA/SBOM/Trivy `2m44s`) | `LIVE_9B3_CUSTOMIZATION_EDITOR_OK` (`9b3-customization-verification.json`, `309/309` Vitest [`67` files; `51/51` merchant], `6/6` builds, `4/4` axe `0` total, `8/8` viewports `0` overflow, HMAC storefront preview parity, `ProductEditorPage` `93.84 kB` lazy chunk) |
| **9B.4** — Product media upload, processing, ordering & scan feedback | `be0882f` (`be0882f1dad0b91a195ae5bf53b990b59cf56ce7`) | [`51539855067`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51539855067) | **5/5 Passed** (Hygiene `0m14s`, OpenAPI `1m38s`, Frontend `2m36s`, Backend `15m10s` [incl. real ClamAV `1.5.5` + `pgsty/silo`], SCA/SBOM/Trivy `3m0s`) | `LIVE_9B4_MEDIA_MANAGEMENT_OK` (`9b4-media-verification.json`, `315/315` Vitest [`68` files; `57/57` merchant], `6/6` builds, `2/2` axe `0` total, `8/8` viewports `0` overflow, `FailClosedEntitlementChecker` `max_storage_mb` `403` preserved) |
| **9B.5** — Collections, size guides, product publishing & storefront sync | `18bffc7` (`18bffc70b223122ecc5029623003d8e44652be6a`) | [`51544907400`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51544907400) | **5/5 Passed** (Hygiene `0m9s`, OpenAPI `1m36s`, Frontend `2m31s`, Backend `19m42s`, SCA/SBOM/Trivy `3m15s`) | `LIVE_9B5_COLLECTIONS_SIZE_GUIDES_PUBLISHING_OK` (`9b5-catalog-publishing-verification.json`, `321/321` Vitest [`69` files; `63/63` merchant], `6/6` builds, `4/4` axe `0` total, `8/8` viewports `0` overflow, real HMAC storefront collection & size-guide parity) |
| **9B.6** — Full catalog integration, regression & Phase 9B closure | Pending Commit | Pending Push | Locally Verified (Closure) | `LIVE_9B6_CATALOG_CLOSURE_OK` (`9b6-catalog-closure-verification.json`, `323/323` Vitest [`70` files; `65/65` merchant], `6/6` builds, `4/4` axe `0` total, `8/8` viewports `0` overflow, `6/6` cross-tenant `404`, `412` conflict, `4/4` fail-closed `403`, `FULFILMENT` `403`) |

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
- **Interruption & Recovery Notes:** Previous session's `task-5227` was canceled mid-test on server restart after Prettier/peers/typecheck/ESLint passed; resumed cleanly on `166e84e`, added `scroll-padding-top` + `A11Y-FOCUS-SCROLL`, reran all frontend gates + `verify-9b2.mjs`. Commit `669dfb8` passed remote CI `51525953418` (`5/5`).

---

## 5. Checkpoint 9B.3 Details

### Implemented
- `apps/merchant-dashboard/src/features/catalog/api/addons-api.ts` — typed wrappers (`listCatalogAddons`, `getCatalogAddon`, `createCatalogAddon`, `updateCatalogAddon`, `getProductAddons`, `replaceProductAddons`) over generated `@commerceos/api-client` DTOs with `X-Tenant-Id`, `If-Match`, and `AbortSignal`.
- `apps/merchant-dashboard/src/features/catalog/validation/addon-validation.ts` — `ADDON_TYPE_OPTIONS` (`TEXT`/`NUMBER`/`OPTION_COMPONENT`), `TEXT_CHARACTER_CLASS_OPTIONS` (monotonic ranks `0/1/2`), `getAllowedCharacterClassOverrides`, `isValidAddonCode`, `isEntitlementBlockedError`, `resolveEffectiveTextSchema`, `resolveEffectiveNumberSchema`, `validateBindingConstraintOverrides`, `validatePreviewTextValue` (reusing `normalizeAddonPrintText` from `@commerceos/validation`), `validatePreviewNumberValue` (preserving `"07"` string semantics), and checked `BigInt` `calculatePreviewPricing` distinguishing base, mandatory, and selected optional charges.
- `apps/merchant-dashboard/src/features/catalog/components/AddonDefinitionDialog.tsx` — workspace add-on manager (type filter, immutable `code`/`type` on edit, `If-Match` `PATCH`, `uppercaseFold` auto-reset when leaving `PRINT_LATIN_UPPER_DIGITS`, unified close/reset handler, active non-archived non-self SKU dropdown for `OPTION_COMPONENT`, `403` `FailClosedEntitlementChecker` notice preserving form input, wider 3-column text-policy grid).
- `apps/merchant-dashboard/src/features/catalog/components/ProductCustomizationPreview.tsx` — compact informational shopper preview (base variant selector, Unicode/grapheme counter, `type="text" inputMode="numeric"` preserving `"07"`, `OPTION_COMPONENT` checkbox, base/mandatory/optional/total breakdown, zero `apps/storefront` imports).
- `apps/merchant-dashboard/src/features/catalog/components/ProductCustomizationSection.tsx` — ordered product add-on bindings editor (bind/move up/down/unbind without deleting definition, self-component exclusion, `Required` toggle, narrowing-only `TEXT`/`NUMBER` overrides, atomic `If-Match` `PUT /merchant/products/{id}/addons`, `412` reload recovery, `CATALOG_READ`/`ARCHIVED` read-only guards, `captureRequestScope`/`isScopeCurrent`/`beginPendingMutation`, aligned `+ Bind add-on` toolbar).
- `apps/merchant-dashboard/src/features/catalog/pages/ProductEditorPage.tsx` — mounted `ProductCustomizationSection` on `customization` tab, wired `customizationDirty` into `hasUnsavedChanges`/`beforeunload`/guards, and kept tab-switch discard dialog copy contextual (`"Discard unsaved details?"` vs `"Discard unsaved customization changes?"`).
- `apps/merchant-dashboard/src/__tests__/customization-editor-9b3.test.tsx` (`7` unit & integration tests) and `apps/merchant-dashboard/e2e/verify-9b3.mjs`.

### `B51`–`B78` Acceptance Matrix
| ID(s) | Status | Verification Evidence |
|---|---|---|
| `B51`–`B52` | `PASS` | Loaded seeded `TEXT`/`NUMBER`/`OPTION_COMPONENT` definitions & ordered product bindings (`print_name`, `print_number`, `sleeve_patch`). |
| `B53` | `BLOCKED_BY_EXISTING_ENTITLEMENT` | `POST /api/v1/merchant/addons` returns `403` under `FailClosedEntitlementChecker` (`feature_addons_enabled`) until Phase `10E`; UI displays honest warning and preserves form inputs (`gift_note_9b3`, `Gift Note`, `49.50`). |
| `B54`–`B57` | `PASS` | Verified immutable `code`/`type` on edit, `If-Match` `PATCH` updating `print_name` `₹150.00 -> ₹175.00`, and `uppercaseFold` reset when leaving `PRINT_LATIN_UPPER_DIGITS`. |
| `B58`–`B65` | `PASS` | Bound/reordered (`print_number,print_name,sleeve_patch`)/narrowed (`maxGraphemesOverride=12`)/saved atomically via `If-Match` `PUT`; verified PostgreSQL persistence after full browser reload; `412` reload recovery covered in unit test. |
| `B66`–`B71` | `PASS` | Shopper preview checked Unicode/grapheme rules, `uppercaseFold`, `"07"` leading zero preservation, optional checkbox (`Woven Sleeve Patch`), and checked `BigInt` base/mandatory/optional/total INR breakdown (`₹2,298.00`). |
| `B72`–`B73` | `PASS` | Non-jersey `pitch-transit-kit-duffel` (`bag_tag_name`, free mandatory `₹0.00`) verified; deactivating an add-on required by a `PUBLISHED` product returned real `409 INVALID_TRANSITION`. |
| `B74` (Storefront parity) | `PASS` | HMAC-signed `POST /api/v1/storefront/products/aero-training-knit-top/configuration/preview` returned `200` with `addonUnitDeltaPaise=32400` (reflecting live `₹175.00` merchant edit + `₹50.00` + `₹99.00`) and rejected missing mandatory `bag_tag_name` (`422`). |
| `B75`–`B76` | `PASS` | Workspace switch to Loomcraft Goods (`18oz Natural Loom Tote`, non-jersey) cleared Kitroom state with zero leakage; cross-tenant probes blocked (`404`/`404`/`404`); duplicate binding `PUT` rejected (`422`). |
| `B77`–`B78` | `PASS` | `FULFILMENT` (`CATALOG_READ`-only) user saw zero mutation controls and direct `PATCH`/`PUT` returned `403`. |
| Sub-option tables | `NOT_APPLICABLE_TO_SUPPORTED_CONTRACT` | Backend models choice options as separate `OPTION_COMPONENT` `addon_definitions` rows linked to tenant SKU variants; no separate sub-option table or stock-adjustment endpoint exists in Phase 3D/9B.3. |

### Verification (`9B.3`)
- **Consolidated Workspace Gates:** Prettier clean, peer check clean, TypeScript `6/6`, ESLint `0` errors/warnings, Vitest **`309/309`** across **`67`** files (`api-client 8`, `validation 7`, `ui 5`, `platform-admin 1`, `merchant-dashboard 51` across `9` files, `storefront 237` across `54` files), production builds **`6/6`** (`ProductsListPage` `14.14 kB`, `DataTable` `16.19 kB`, `ProductEditorPage` `93.84 kB` / `24.65 kB` gzip, `index` `591.88 kB` / `181.44 kB` gzip, `index.css` `37.95 kB` / `7.85 kB` gzip), `pnpm audit --audit-level=high` (`1 low | 1 moderate`), `git diff --check` clean. *(OpenAPI/backend unchanged; remote CI runs `OpenAPI Contract & Client Drift` on push.)*
- **Live Acceptance:** `LIVE_9B3_CUSTOMIZATION_EDITOR_OK` (`docs/evidence/phase-9b/9b3-customization-verification.json`) on disposable PG clone + real Spring Boot JAR + isolated Redis DB `15`.
- **Axe & Responsive:** `4/4` states `0` critical / `0` serious / `0` total violations; `8/8` viewports (`320`–`1920`) `0` horizontal overflow; `0` unexpected console errors (`8` scoped security/contract probes); `0` page errors.
- **Visual Evidence (`docs/evidence/phase-9b/`):** `9b3-customization-preview.png`, `9b3-addon-definitions-dialog.png`, `9b3-required-guard.png`, `9b3-loomcraft-customization.png`, `9b3-customization-mobile.png` (all visually inspected; aligned `+ Bind add-on` button and widened 3-column text-policy select grid).
- **Persistent DB:** Untouched (`V061`, `61` successful, `0` failed, `80` `FORCE RLS`, `tenants=2`, `publishedProducts=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchantUsers=0`, `memberships=0`).
- **Remote CI:** Commit `49c7a32` passed remote CI `51531971847` (`5/5`).

---

## 6. Checkpoint 9B.4 Details

### Implemented
- `apps/merchant-dashboard/src/features/catalog/api/media-api.ts` — typed wrappers over `MerchantMediaController` (`initiateMediaUpload`, `completeMediaUpload`, `getMediaUploadStatus`, `listProductImages`, `updateProductImage`) plus narrowly scoped `uploadFileToPresignedPost` (`XMLHttpRequest`, `withCredentials = false`, strips `Authorization`/`Cookie`/`X-CSRF-Token`/`X-Tenant-Id`/`X-Internal-Tenant-Host`, appends `formFields` strictly before `file`, tracks upload progress & abort uncertainty).
- `apps/merchant-dashboard/src/features/catalog/validation/media-validation.ts` — reuses `ALLOWED_MEDIA_CONTENT_TYPES` (`image/jpeg`, `image/png`) and `MAX_MEDIA_UPLOAD_BYTES` (`10 MB`) from `@commerceos/validation`; rejects SVG/WebP/extension mismatches/empty/oversized; validates HTTPS-or-loopback signed URLs without embedded credentials; exact `ProductImageStatus` meta (`UPLOADING`/`QUARANTINED`/`SCANNING`/`PUBLISHED`/`REJECTED`); bounded polling constants (`2000ms` × `20`); `sortProductImages` & `getPrimaryPublishedImageId`.
- `apps/merchant-dashboard/src/features/catalog/components/ProductMediaSection.tsx` — accessible dropzone + `sr-only` labeled `<input type="file">`, local `URL.createObjectURL` preview with deterministic `revokeObjectURL` cleanup, duplicate-upload prevention, honest `403` `FailClosedEntitlementChecker` (`max_storage_mb`) notice preserving inputs, bounded scan polling (stops on terminal/unmount/workspace-switch/timeout), safe `aspect-[4/5]` derivative cards (zero `quarantineKey`/`stagedKey` exposure), immutable `REJECTED` malware cards, inline `If-Match` metadata edit, keyboard `Move up`/`Move down` swap with honest partial-failure reporting, `Hide`/`Restore` confirmation with `422 APPROVED_IMAGE_ALT_TEXT_REQUIRED` guard, and `412` reload recovery.
- `apps/merchant-dashboard/src/features/catalog/pages/ProductEditorPage.tsx` — mounted `ProductMediaSection` on `media` tab (keyed by `${tenantId}:${productId}`) and wired `mediaDirty` into `hasUnsavedChanges`, `beforeunload`, navigation, and contextual discard dialog copy.
- `apps/merchant-dashboard/src/__tests__/product-media-9b4.test.tsx` (`6` tests) and `apps/merchant-dashboard/e2e/verify-9b4.mjs`.

### `B79`–`B104` Acceptance Matrix
| ID(s) | Status | Verification Evidence |
|---|---|---|
| `B79`–`B80` | `PASS` | Integrated all 5 `MerchantMediaController` endpoints and loaded seeded `PUBLISHED` images (plus disposable `SCANNING`/`REJECTED` rows). |
| `B81`–`B83` | `PASS` | Accessible `sr-only` labeled file input + dropzone (critical axe `label` defect caught & fixed); SVG, WebP, extension mismatch, empty, and `>10 MB` files rejected client-side. |
| `B84`, `B100` | `BLOCKED_BY_EXISTING_ENTITLEMENT` | `POST /api/v1/merchant/media/uploads` returns `403` under `FailClosedEntitlementChecker` (`max_storage_mb`, Phase `10E`); UI displays honest warning and preserves selected file + alt text. |
| `B85`–`B88` | `PASS` | Presigned POST header hygiene (`withCredentials=false`, no CSRF/auth/tenant headers, `formFields` before `file`), progress/abort uncertainty, duplicate prevention, and exact lifecycle states verified in unit tests & UI. |
| `B89`–`B91` | `PASS_VIA_CI_BACKEND_IT` | Unmodified backend `CatalogMediaSecurityIntegrationTest` covers real ClamAV `1.5.5` clean scan, EICAR/SVG/HTML/EXE/ZIP/bomb rejection, and transient `UNAVAILABLE`/`TIMEOUT` fail-closed retry (passes on CI `51531971847` `Backend Quality & PostgreSQL Tests`; local workstation Docker VM hit `3.5 GiB` ceiling with leftover Testcontainers containers, now cleaned up). |
| `B92`–`B94` | `PASS` | Zero `quarantineKey`/`stagedKey` leakage in DOM; honest preview-delivery-boundary alert (`GET /api/v1/storefront/media/{id}` requires HMAC BFF headers); local object URL revoked on clear/unmount. |
| `B95`–`B98` | `PASS` | Keyboard `Move up`/`Move down` reorder (with honest partial-swap failure handling) and `If-Match` `PATCH` alt-text/variant edits persisted live; `Hide`/`Restore` lifecycle verified. |
| `B99` | `PASS` | Single-image `PUBLISHED` product (`Endurance Merino Crew Pair`) rejected hiding last approved image with real `422 APPROVED_IMAGE_ALT_TEXT_REQUIRED`. |
| `B101`–`B103` | `PASS` | Cross-tenant `GET /products/{loomId}/images` blocked (`404`); workspace switch to Loomcraft cleared Kitroom rejected fixture; bounded scan polling stopped without marking pending clean. |
| `B104` | `PASS` | `FULFILMENT` (`CATALOG_READ`-only) hid mutations and backend rejected `POST /uploads` (`403`); `2/2` axe `0` total; `8/8` viewports `0` overflow. |

### Verification (`9B.4`)
- **Consolidated Workspace Gates:** Prettier clean, peer check clean, TypeScript `6/6`, ESLint `0` errors/warnings, Vitest **`315/315`** across **`68`** files (`api-client 8`, `validation 7`, `ui 5`, `platform-admin 1`, `merchant-dashboard 57` across `10` files, `storefront 237` across `54` files), production builds **`6/6`**, `pnpm audit --audit-level=high` (`1 low | 1 moderate`), `git diff --check` clean. *(OpenAPI/backend unchanged; remote CI runs `OpenAPI Contract & Client Drift` and `CatalogMediaSecurityIntegrationTest` on push.)*
- **Live Acceptance:** `LIVE_9B4_MEDIA_MANAGEMENT_OK` (`docs/evidence/phase-9b/9b4-media-verification.json`) on disposable PG clone + real Spring Boot JAR + isolated Redis DB `12`: `2/2` axe `0` critical/serious/total, `8/8` viewports (`320`–`1920`) `0` overflow, `0` unexpected console errors (`4` scoped probes), `0` page errors.
- **Visual Evidence (`docs/evidence/phase-9b/`):** `9b4-media-editor-desktop.png`, `9b4-media-editor-mobile.png` (visually inspected; fixed critical `label` axe finding and `320px` `[overflow-wrap:anywhere]` overflow).
- **Persistent DB:** Untouched (`V061`, `61` successful, `0` failed, `80` `FORCE RLS`, `tenants=2`, `publishedProducts=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchantUsers=0`, `memberships=0`).
- **Remote CI:** Commit `be0882f` passed remote CI `51539855067` (`5/5`, including `Backend Quality & PostgreSQL Tests` `15m10s` with real ClamAV `1.5.5` `CatalogMediaSecurityIntegrationTest`).

---

## 7. Checkpoint 9B.5 Details

### Implemented
- `apps/merchant-dashboard/src/features/catalog/api/collections-api.ts` — typed wrappers (`listCatalogCollections`, `getCatalogCollection`, `createCatalogCollection`, `updateCatalogCollection`, `replaceCollectionProducts`, `publishCatalogCollection`, `archiveCatalogCollection`) reusing generated `@commerceos/api-client` DTOs, `X-Tenant-Id`, `If-Match`, and `AbortSignal`.
- `apps/merchant-dashboard/src/features/catalog/api/size-guides-api.ts` — typed wrappers (`listSizeGuides`, `getSizeGuide`, `createSizeGuide`, `updateSizeGuide`).
- `apps/merchant-dashboard/src/features/catalog/validation/size-guide-validation.ts` — deterministic `cm`/`in` `HALF_UP` conversion mirroring `apps/storefront/src/lib/storefront/size-guide.ts` & backend `MeasurementUnit.convertTo`, `validateSizeGuideTable`, and advisory `evaluateProductPublicationReadiness`.
- `apps/merchant-dashboard/src/features/catalog/pages/CollectionsPage.tsx` — lazy-loaded `/collections` (`15.73 kB` / `5.07 kB` gzip) reusing `DataTableContainer`/`DataTableToolbar`/`DataTableHeaderCell`/`DataTableLoadingRows`/`DataTableEmptyRow`, server `status` filter, keyset cursor stack with expired-cursor reset, honest loaded-page filter, zero fabricated member counts, and `CollectionEditorDialog` (create/edit, locked slug once `PUBLISHED`, member product ordering `PUT`, publish/archive, `If-Match`/`412` recovery, dirty close guard).
- `apps/merchant-dashboard/src/features/catalog/pages/SizeGuidesPage.tsx` — lazy-loaded `/size-guides` (`15.20 kB` / `4.98 kB` gzip) reusing `DataTableContainer`, server `active` filter, keyset cursor stack, and `SizeGuideEditorDialog` (accessible canonical `<table>` editor, add/rename/remove cols/rows, read-only `cm`/`in` preview toggle that never mutates canonical values, always sends `measurements` alongside `unitDefault`, dirty close guard).
- `apps/merchant-dashboard/src/features/catalog/components/ProductPublishPanel.tsx` — mounted on `publish` tab of `ProductEditorPage.tsx` with advisory readiness checklist, real `POST /publish` (`If-Match`, backend `violations[]` list), honest `DRAFT -> PUBLISHED -> ARCHIVED` (no unpublish) lifecycle note, size-guide assignment `PATCH`, and single-collection lookup/toggle avoiding N+1 requests.
- Extended `catalog-api.ts` (`publishCatalogProduct`), `routes.ts` (`size-guides` route), `permissions.ts` (`"size-guides": { anyOf: ["CATALOG_READ"] }`), `nav-config.ts` (`Ruler` icon), `AppRouter.tsx` (lazy routes, removed placeholders), and `ProductEditorPage.tsx` (mounted `ProductPublishPanel`, wired `publishDirty`).
- Added `apps/merchant-dashboard/src/__tests__/collections-size-guides-9b5.test.tsx` (`6` tests) and `apps/merchant-dashboard/e2e/verify-9b5.mjs`.

### `B105`–`B136` Acceptance Matrix
| ID(s) | Status | Verification Evidence |
|---|---|---|
| `B105`–`B114`, `B132` | `PASS` | Created `Winter Matchday`, rejected empty publish (`422 COLLECTION_PRODUCTS_REQUIRED`), assigned published `Aero Training Knit Top` (+ draft when present), published `winter-matchday`, confirmed slug lock once `PUBLISHED`, and verified real HMAC `GET /api/v1/storefront/collections/winter-matchday` returned `products` with `aero-training-knit-top` only (draft products excluded). |
| `B115`–`B122` | `PASS` | Created domain-neutral `Gear Bag Specs` (`CM`), verified `40 cm -> 15.75 in` read-only preview parity without mutating canonical input (`40`), and validated `unitDefault` + `measurements` payload contract. |
| `B123`–`B125`, `B131`, `B133`–`B134` | `PASS` | Assigned `Gear Bag Specs` to `Pitch Transit Kit Duffel` via `If-Match` `PATCH` and verified exact HMAC storefront `GET /api/v1/storefront/products/pitch-transit-kit-duffel` `sizeGuide` parity (`CM`, `width=40`). |
| `B126`–`B130` | `PASS_UNIT_AND_UI` | `ProductPublishPanel` advisory checklist, `POST /publish` `violations[]` rendering on `DRAFT` product, honest `no unpublish` note, and dirty-state protection verified in `collections-size-guides-9b5.test.tsx` (`POST /merchant/products` creation remains fail-closed pending Phase `10E`, so new end-to-end draft creation was not bypassed). |
| `B135`–`B136` | `PASS` | Cross-tenant `GET /merchant/collections/{loomId}` blocked (`404`); workspace switch to Loomcraft Goods cleared Kitroom collections cleanly; `FULFILMENT` read-only user saw no mutation controls and direct `POST` to `/collections` & `/size-guides` returned `403`/`403`. |

### Verification (`9B.5`)
- **Consolidated Workspace Gates:** Prettier clean, peer check clean, TypeScript `6/6`, ESLint `0` errors/warnings, Vitest **`321/321`** across **`69`** files (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 63/11`, `storefront 237/54`), production builds **`6/6`** (`ProductsListPage` `14.20 kB` / `4.58 kB` gzip, `SizeGuidesPage` `15.20 kB` / `4.98 kB` gzip, `CollectionsPage` `15.73 kB` / `5.07 kB` gzip, `ProductEditorPage` `113.87 kB` / `29.25 kB` gzip, `index` `593.58 kB` / `181.92 kB` gzip, `index.css` `39.19 kB` / `8.07 kB` gzip), `pnpm audit --audit-level=high` (`1 low | 1 moderate`), `git diff --check` clean. *(OpenAPI/backend unchanged; remote CI runs `OpenAPI Contract & Client Drift` and `Backend Quality & PostgreSQL Tests` on push.)*
- **Live Acceptance:** `LIVE_9B5_COLLECTIONS_SIZE_GUIDES_PUBLISHING_OK` (`docs/evidence/phase-9b/9b5-catalog-publishing-verification.json`) on disposable PG clone (`55451`) + real Spring Boot JAR (`18090`) + isolated Redis DB `11`: `4/4` axe `0` critical/serious/total, `8/8` viewports (`320`–`1920`) `0` overflow, `0` unexpected console errors (`4` scoped probes), `0` page errors.
- **Visual Evidence (`docs/evidence/phase-9b/`):** `9b5-collection-editor.png`, `9b5-size-guides-editor.png`, `9b5-publish-readiness.png`, `9b5-collections-mobile.png` (all visually inspected; zero defects).
- **Persistent DB:** Untouched (`V061`, `61` successful, `0` failed, `80` `FORCE RLS`, `tenants=2`, `publishedProducts=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchantUsers=0`, `memberships=0`).
- **Remote CI:** Commit `18bffc7` passed remote CI `51544907400` (`5/5`: Hygiene `0m9s`, OpenAPI `1m36s`, Frontend `2m31s`, Backend `19m42s`, SCA/SBOM/Trivy `3m15s`).

---

## 8. Checkpoint 9B.6 Details & Phase 9B Closure

### Targeted Audit & Remediation
- Read-only static audit across all `21` files under `apps/merchant-dashboard/src/features/catalog/` confirmed: zero `localStorage`/`sessionStorage`, zero `dangerouslySetInnerHTML`/`innerHTML`, zero `apps/storefront` imports, zero raw `fetch(` calls (presigned `XMLHttpRequest` only in `media-api.ts`), checked `BigInt` money math (`catalog-money.ts`, `addon-validation.ts`), and 100% tenant-scoped `merchantQueryKeys.tenant(tenantId)` query keys.
- Caught and fixed two genuine state-isolation gaps:
  1. `ProductTaxonomyPanel.tsx` — wired `onDirtyChange` (exact set comparison against server category/attribute baseline + unmount cleanup) and disabled no-op `Save categories` / `Save attributes` buttons when reverted to baseline.
  2. `ProductEditorPage.tsx` — added explicit `key={\`${tenantId}:${product.id}\`}` on `ProductTaxonomyPanel`, `ProductVariantsSection`, and `ProductCustomizationSection` (matching `ProductMediaSection` and `ProductPublishPanel`), and integrated `taxonomyDirty` into `hasUnsavedChanges`, `beforeunload`, `Back to products`, and contextual tab-switch discard dialogs (`"Discard unsaved taxonomy changes?"`).
- Added `apps/merchant-dashboard/src/__tests__/catalog-closure-9b6.test.tsx` (`2` integration tests: taxonomy dirty-state guard/revert/save + `ARCHIVED` read-only lock across editor tabs) and `apps/merchant-dashboard/e2e/verify-9b6.mjs`.

### Golden Journeys (`A`–`P`) & `B01`–`B152` Traceability Summary
| Range / Journey | Status | Evidence Source |
|---|---|---|
| `B01`–`B20` (Product listing, status filter, cursor stack, drawer, archive, tenant/RBAC) | `PASS` | `9B.1` (`166e84e`/`51381052485`, `LIVE_9B1_CATALOG_LIST_OK`) + `9B.6` (`9b6-catalog-overview-desktop.png`, `9B6-RBAC`) |
| `B21`–`B50` (Product editor, categories, attributes, variant editing, matrix, `If-Match`) | `PASS` (`POST /products`, `POST /variants` `BLOCKED_BY_EXISTING_ENTITLEMENT`) | `9B.2` (`669dfb8`/`51525953418`, `LIVE_9B2_PRODUCT_EDITOR_OK`) + `9B.6` (`9B6-DIRTY-GUARD`, `9B6-SECURITY-MATRIX`) |
| `B51`–`B78` (Customization add-ons, pricing, Unicode/`"07"` preview, HMAC parity) | `PASS` (`POST /addons` `BLOCKED_BY_EXISTING_ENTITLEMENT`; sub-option table `NOT_APPLICABLE_TO_SUPPORTED_CONTRACT`) | `9B.3` (`49c7a32`/`51531971847`, `LIVE_9B3_CUSTOMIZATION_EDITOR_OK`) + `9B.6` |
| `B79`–`B104` (Media upload hygiene, ClamAV feedback, reorder, alt-text, last-image `422`) | `PASS` (`POST /media/uploads` `BLOCKED_BY_EXISTING_ENTITLEMENT`; real ClamAV IT `PASS_VIA_CI_BACKEND_IT`) | `9B.4` (`be0882f`/`51539855067`, `LIVE_9B4_MEDIA_MANAGEMENT_OK`) + `9B.6` |
| `B105`–`B136` (Collections, size guides `cm`/`in`, publish violations, HMAC parity) | `PASS` (`B126`–`B130` `PASS_UNIT_AND_UI` due to fail-closed product creation) | `9B.5` (`18bffc7`/`51544907400`, `LIVE_9B5_COLLECTIONS_SIZE_GUIDES_PUBLISHING_OK`) + `9B.6` |
| `B137`–`B152` (Integrated catalog closure, cross-tenant `6/6`, `412`, `4/4` entitlements, `ARCHIVED` lock, dirty-state protection, axe, `8/8` viewports) | `PASS` | `9B.6` (`catalog-closure-9b6.test.tsx`, `LIVE_9B6_CATALOG_CLOSURE_OK`, `9b6-catalog-closure-verification.json`) |

- **Golden Journeys `A`–`P`:** All supported catalog journeys pass across `9B.1`–`9B.6` live scripts (`verify-9b1.mjs`–`verify-9b6.mjs`) and unit/integration suites. Journeys requiring runtime creation of new `products`, `variants`, `addons`, or `media/uploads` remain honestly marked **`BLOCKED_BY_EXISTING_ENTITLEMENT`** (`FailClosedEntitlementChecker` `403` preserved untouched pending Phase **`10E`**).

### Final Consolidated Verification (`9B.6`)
- **Frontend Gates:** Prettier clean, peer check clean, TypeScript **`6/6`**, ESLint **`0`** errors/warnings, Vitest **`323/323` across `70` files** (`api-client 8/1`, `validation 7/1`, `ui 5/1`, `platform-admin 1/1`, `merchant-dashboard 65/12`, `storefront 237/54`), production builds **`6/6`**, `pnpm audit --audit-level=high` (`1 low | 1 moderate`), `git diff --check` clean.
- **Merchant Dashboard Production Bundle Sizes (`vite build`):**
  - `index`: `593.58 kB` / `181.92 kB` gzip (existing non-blocking Vite `>500 kB` advisory)
  - `index.css`: `39.19 kB` / `8.07 kB` gzip
  - `ProductEditorPage`: `114.41 kB` / `29.40 kB` gzip (lazy)
  - `CollectionsPage`: `15.73 kB` / `5.07 kB` gzip (lazy)
  - `SizeGuidesPage`: `15.20 kB` / `4.98 kB` gzip (lazy)
  - `ProductsListPage`: `14.20 kB` / `4.58 kB` gzip (lazy)
  - `size-guide-validation`: `14.20 kB` / `5.53 kB` gzip
  - `catalog-format`: `12.36 kB` / `4.74 kB` gzip
  - `ProductStatusBadge`: `4.06 kB` / `0.84 kB` gzip
  - `catalog-validation`: `3.38 kB` / `1.27 kB` gzip
  - `size-guides-api`: `0.62 kB` / `0.31 kB` gzip
- **Backend Regression Baseline (Unchanged Java/Flyway):** Zero backend Java or Flyway changes across all of Phase `9B` (`9B.1`–`9B.6`). Previous full local backend regression baseline remains **`689/689` across `128` Surefire suites** (`V061`, `61` successful migrations, `80` `FORCE RLS` tables), verified continuously on every push via remote CI `Backend Quality & PostgreSQL Tests` + `OpenAPI Contract & Client Drift` (including real ClamAV `1.5.5` + `pgsty/silo`).
- **Live Acceptance (`9B.6`):** `LIVE_9B6_CATALOG_CLOSURE_OK` (`docs/evidence/phase-9b/9b6-catalog-closure-verification.json`) on disposable PG clone (`55452`) + real Spring Boot JAR (`18089`) + isolated Redis DB `10`: `4/4` axe `0` critical/serious/total, `8/8` viewports (`320`–`1920`) `0` overflow, `6/6` cross-tenant `404` (`products`, `variants`, `addons`, `images`, `collections`, `size-guides`), stale `If-Match` `412`, `4/4` fail-closed entitlement `403`, storefront cross-tenant `404`, `FULFILMENT` `403`, `0` unexpected console errors (`12` scoped probes), `0` page errors.
- **Visual Evidence (`docs/evidence/phase-9b/`):** `9b6-catalog-overview-desktop.png`, `9b6-catalog-taxonomy-dirty-dialog.png` (both visually inspected; zero defects).
- **Persistent DB & Backups:** Untouched (`V061`, `61` successful, `0` failed, `80` `FORCE RLS`, `tenants=2`, `publishedProducts=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchantUsers=0`, `memberships=0`); external SQL backups preserved.
- **Preserved Open Gates:** `FailClosedEntitlementChecker` runtime billing/quotas (Phase `10E`), `G80` `MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, live notification sender verification, `MAIN_PROTECTED=False`, `R-02`–`R-05` & `R-07`, CA/GST & DPDP reviews, prod infra, `1 low | 1 moderate` npm advisories, field CWV, Razorpay iframe a11y, and guest lost-response recovery.
