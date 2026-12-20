# Phase 8D Report — Product Detail Experience (`8D.1`–`8D.3`)

- **Current Status:** Checkpoint **8D.1 Implemented & Verified Locally — Ready to Commit/Push** (`8D.2` and `8D.3` next; Phases `8D.4`–`11E` untouched).
- **Scope Boundary:** This phase implements checkpoints `8D.1`–`8D.3` only (`/products/[slug]` SSR foundation, premium responsive PDP + accessible media gallery + dialog enlargement, and dynamic variant selection/pricing/availability). Interactive size guides, customization add-on forms, PIN-code serviceability widgets, sticky mobile purchase bars, cart mutations, and Phase 8D closure remain deferred to `8D.4`–`8D.6`.

## 1. Checkpoint Progress Matrix (`8D.1`–`8D.6`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8D.1 | Complete | Passed (`DevDemoSeedersIntegrationTest` & `CatalogAndStorefrontSearchIntegrationTest` & `ModuleArchitectureTests` & `OpenApiContractSyncTest`, `pnpm openapi:check`, `pnpm format:check`, `pnpm -r typecheck` `6/6`, `pnpm lint` [`0` errors/`0` warnings], `pnpm test` [`30` files / `136/136` passed: `114/114` `@commerceos/storefront` across `25` files], `pnpm build` `6/6`, live Spring Boot + PostgreSQL + Redis + MinIO + Chromium `LIVE_8D1_ACCEPTANCE_OK`) | Pending | Pending | Ready to Commit |
| 8D.2 | Pending | | | | |
| 8D.3 | Pending | | | | |
| 8D.4 | Deferred | | | | |
| 8D.5 | Deferred | | | | |
| 8D.6 | Deferred | | | | |

## 2. Backend Product-Detail Contract Audit & Smallest Compatible Extension

| Endpoint / Boundary | Method | Generated DTO / Contract | Supported Fields & Constraints | Frontend Consumer | Security & Tenant Enforcement | Limitations / Notes |
|---|---|---|---|---|---|---|
| `/api/v1/storefront/products/{slug}` | `GET` | `PublicProductDetail` | `id`, `slug`, `title`, `description`, `countryOfOrigin` (ISO alpha-2), `codAllowed`, `minPricePaise`, `maxPricePaise`, `compareAtPaise`, `currency` (`INR`), `sizeGuide` (`ResolvedSizeGuideDto`), `variants` (`PublicVariantDetail[]`), `images` (`PublicMediaSummary[]` incl. optional `variantId` & `sortOrder`), `categories`, `attributes`, `addons` (`PublicProductAddon[]`), `publishedAt` | `fetchPublishedProductDetail`, `adaptProductDetail`, `/products/[slug]` (`8D.1`+) | HMAC-signed `X-Internal-Tenant-Host`, active tenant domain, `ProductStatus.PUBLISHED`, >=1 active INR variant (`weight_g > 0`), >=1 approved non-empty-alt image, slug validated (`[a-z0-9-]+`, `2..160`), `FORCE RLS`, HTTP `404` on draft/missing/cross-tenant | Added additive `Boolean inStock` on `PublicVariantDetail` populated inside `StorefrontReadService` via `InventoryReadFacade.findActiveInventoryByVariantIds` (`available > 0`, fail-closed `false` when untracked); raw stock counts omitted cleanly |
| `/api/v1/storefront/search/suggestions` | `GET` | `PublicSearchSuggestion[]` | `productId`, `slug`, `title`, `matchedSku`, `suggestionType`, `minPricePaise`, `currency`, `primaryImage` | `adaptSearchSuggestion` -> `/products/[validated-slug]` (`8D.1`+) | Rate-limited `30 req/min/IP` fail-closed | General `Enter` search still routes to `/products?q=...`; valid suggestion slugs route directly to `/products/[slug]` |
| `/api/v1/storefront/media/{mediaId}` | `GET` | `PublicMediaBinary` | `image/jpeg` or `image/png` sanitized `640x800` studio derivatives | `ProductDetailView` (`8D.1`+) | Same-origin BFF media proxy, `default-src 'none'`, `nosniff`, `no-store` | Zero unauthenticated or external image hotlinks |

- **Backend & Seeder Adjustments (`8D.1`):**
  - Added `"inventory :: application"` to [`apps/backend/src/main/java/com/commerceos/storefront/package-info.java`](file:///c:/Projects/CommerceOS/apps/backend/src/main/java/com/commerceos/storefront/package-info.java) (strictly acyclic DAG verified by `ModuleArchitectureTests`).
  - Added additive `Boolean inStock` to `PublicVariantDetail` in [`PublicCatalogModels.java`](file:///c:/Projects/CommerceOS/apps/backend/src/main/java/com/commerceos/catalog/application/PublicCatalogModels.java) (preserving 9-arg convenience constructor) and enriched variant stock availability inside [`StorefrontReadService.java`](file:///c:/Projects/CommerceOS/apps/backend/src/main/java/com/commerceos/storefront/application/StorefrontReadService.java) (`snapshot != null && snapshot.available() > 0`). Regenerated `openapi.json` & `@commerceos/api-client` cleanly (`pnpm openapi:generate` / `pnpm openapi:check`).
  - Added local-only idempotent [`DevDemoInventorySeeder.java`](file:///c:/Projects/CommerceOS/apps/backend/src/main/java/com/commerceos/inventory/internal/seed/DevDemoInventorySeeder.java) (`@Profile("local & !prod & !worker")`) creating origin `StockLocation` (`kr-blr-01` for `kitroom`, `lc-jai-01` for `loomcraft`) and ledger-backed `INITIALIZE` stock via `InventoryInitializationService` (positive stock on primary demo SKUs + zero stock on `KR-MTSJ-L` & `LC-TSTR-240`). Ordered demo seeders deterministically (`Tenant` -> `Catalog`/`Storefront` -> `Inventory`).

## 3. Checkpoint 8D.1 — Product Detail Infrastructure, Routing & Navigation

- **Typed Data Layer (`apps/storefront/src/lib/storefront/`):**
  - `product-detail-types.ts`: Strict presentation models over generated DTOs (`ProductDetailModel`, `ProductVariantModel`, `ProductVariantAxisModel`, `ProductGalleryImageModel`, preserving `sizeGuide` and `addons` cleanly for deferred `8D.4`).
  - `product-presentation.ts`: Validates `id`, `normalizeContentSlug`, integer minor-unit `INR` prices, safe `countryOfOrigin` alpha-2 display via `Intl.DisplayNames`, deduplicated BFF media URLs, fail-closed `inStock = v.inStock === true`, and `buildProductDetailHref`.
  - `product-detail.ts`: Server-only (`assertServerRuntime`) HMAC-signed loader rejecting invalid/traversal slugs locally (`NOT_FOUND` without calling Spring Boot) and differentiating `OK`, `NOT_FOUND`, `UNAVAILABLE`, and `ERROR`.
- **SSR Route & Navigation Integration:**
  - Created dynamic App Router route `apps/storefront/src/app/products/[slug]/page.tsx` (`force-dynamic`, `no-store`, conservative `noindex, nofollow` metadata without header-derived host links, true HTTP `404` for unknown storefronts, draft products, invalid slugs, and cross-tenant slugs, plus `StorefrontServiceErrorView` on outages).
  - Created Server Component foundation [`ProductDetailView.tsx`](file:///c:/Projects/CommerceOS/apps/storefront/src/components/product/ProductDetailView.tsx) reusing shared `Breadcrumb`, `MediaFrame` (`4/5`), `PriceDisplay`, `AvailabilityBadge`, `Badge`, and `Divider` with preserved `Asha QA` SSR shopper continuity and strict nonce CSP.
  - Updated [`search.ts`](file:///c:/Projects/CommerceOS/apps/storefront/src/lib/storefront/search.ts) so autocomplete suggestions with valid published slugs navigate directly to `/products/[validated-slug]`, completing direct PDP navigation from homepage, `/products`, `/collections/[slug]`, and search suggestions.
- **Database Preservation:** Zero Flyway migrations or production schema changes; persistent PostgreSQL preserved at **`61` migrations through `V061`** and **`80` `FORCE RLS` tables** (`DevDemoInventorySeeder` operates purely via `app_runtime` in `local` profile).
