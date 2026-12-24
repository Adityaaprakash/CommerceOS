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
| **9B.2** — Product editor, categories, attributes & variant matrix | `669dfb8` (`669dfb8f1160290242fc6d934c59dd3e0833ebbc`) | [`51525953418`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51525953418) | **5/5 Passed** (Hygiene `0m8s`, OpenAPI `1m46s`, Frontend `1m53s`, Backend `17m42s`, SCA/SBOM/Trivy `3m16s`) | `LIVE_9B2_PRODUCT_EDITOR_OK` (`9b2-product-editor-verification.json`, `302/302` Vitest [`66` files; `44/44` merchant], `6/6` builds, `5/5` axe `0` total, `8/8` viewports `0` overflow, `A11Y-FOCUS-SCROLL` passed, `ProductEditorPage` `51.44 kB` lazy chunk) |
| **9B.3** — Customization add-ons, pricing configuration & preview | `49c7a32` (`49c7a320cceacdfd341e0ebe7b8a15efb0171eea`) | [`51531971847`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51531971847) | **5/5 Passed** (Hygiene `0m10s`, OpenAPI `1m27s`, Frontend `1m52s`, Backend `19m18s`, SCA/SBOM/Trivy `2m44s`) | `LIVE_9B3_CUSTOMIZATION_EDITOR_OK` (`9b3-customization-verification.json`, `309/309` Vitest [`67` files; `51/51` merchant], `6/6` builds, `4/4` axe `0` total, `8/8` viewports `0` overflow, HMAC storefront preview parity, `ProductEditorPage` `93.84 kB` lazy chunk) |
| **9B.4** — Product media upload, processing, ordering & scan feedback | Pending Commit | Pending Push | Locally Verified | `LIVE_9B4_MEDIA_MANAGEMENT_OK` (`9b4-media-verification.json`, `315/315` Vitest [`68` files; `57/57` merchant], `6/6` builds, `2/2` axe `0` total, `8/8` viewports `0` overflow, `FailClosedEntitlementChecker` `max_storage_mb` `403` preserved; real ClamAV IT verified in CI) |
| **9B.5** — Collections, size guides, product publishing & storefront sync | Pending | Pending | Not started | — |
| **9B.6** — Full catalog integration, regression & Phase 9B closure | Pending | Pending | Not started | — |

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
