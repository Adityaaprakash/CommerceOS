# Phase 8C Report — Catalog, Search & URL Filters (`8C.1`–`8C.3`)

- **Current Status:** Phase **8C.1 Complete Locally (Ready for Commit & CI Gate)**; `8C.2`–`8C.3` Next; `8C.4`–`8C.6` Deferred.
- **Scope Boundary:** Checkpoints `8C.1`–`8C.3` deliver the typed catalog discovery infrastructure, `/products` server-rendered catalog route with cursor pagination, and backend-supported faceted filters/sorting/mobile drawer. Global header search/autocomplete (`8C.4`), final UX refinement (`8C.5`), and full Phase `8C` closure (`8C.6`) remain deferred.

## 1. Checkpoint Progress Matrix (`8C.1`–`8C.6`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8C.1 | Complete | Passed (`19` files / `89/89` `@commerceos/storefront` Vitest tests including `catalog-url-state.test.ts` `7/7` & MSW `catalog-products-server.test.ts` `3/3`; `typecheck`, `eslint`, `prettier --check .`, `next build`, and live Spring Boot `LIVE_8C1_BACKEND_CONTRACT_OK`) | Pending | Pending | Ready to Commit |
| 8C.2 | Pending | | | | |
| 8C.3 | Pending | | | | |
| 8C.4 | Deferred | | | | |
| 8C.5 | Deferred | | | | |
| 8C.6 | Deferred | | | | |

## 2. Backend Catalog Contract Audit (`StorefrontController` / `PublicCatalogService` / `@commerceos/api-client`)

| Endpoint | Method | DTO / Contract | Supported Parameters & Constraints | Frontend Consumer | Security & Tenant Enforcement | Unsupported / Deferred Capabilities |
|---|---|---|---|---|---|---|
| `/api/v1/storefront/config` | `GET` | `StorefrontConfigResponse` | Tenant config, visible `categories: PublicCategoryRef[]`, `filterableAttributes: PublicFilterableAttribute[]` (`code`, `label`, `type`, `variantAxis`, `values`) | `buildCatalogFacetModel`, shell bootstrap | HMAC-signed host, active tenant domain, `ThemeStatus.PUBLISHED` | No per-option facet item counts or price histogram bounds in `config` |
| `/api/v1/storefront/products` | `GET` | `PublicProductPage` (`items: PublicProductCard[]`, `nextCursor`, `hasMore`) | `q` (`<=120`), `category` (`[a-z0-9-]+`, includes visible descendant tree), `collection` (`[a-z0-9-]+`), `attr` (`code:val1,val2`, max `10` attrs / `20` values; OR within attr, AND across attrs), `minPrice` & `maxPrice` (integer INR **paise**, `0..MAX_SAFE_INTEGER`, `minPrice <= maxPrice`), `sort` (`NEWEST`, `PRICE_ASC`, `PRICE_DESC`, `RELEVANCE` [requires non-empty `q`]), `cursor` (signed token `<=512` chars bound to tenant + query + sort), `limit` (`1..100`) | `fetchCatalogProducts`, `/products` (`8C.2`), filter/sort UI (`8C.3`) | `FORCE RLS` + tenant-scoped SQL, `ProductStatus.PUBLISHED`, active `INR` variant (`weight_g > 0`), published primary image with non-empty alt text, HMAC cursor validation (`400` on cross-tenant/sort-mismatch tamper) | **`availability` / `inStock` rejected `422` (`UNSUPPORTED_FILTER`)**; `RELEVANCE` without `q` rejected `422` (`SORT_REQUIRES_QUERY`); no total count, no backward cursor, no `NAME_ASC`/`NAME_DESC` |
| `/api/v1/storefront/collections` | `GET` | `PublicCollectionPage` | `cursor`, `limit` (`1..100`) | `buildCatalogFacetModel` collection list, `/collections` | `CollectionStatus.PUBLISHED`, tenant-scoped | No collection product counts |
| `/api/v1/storefront/collections/{slug}` | `GET` | `PublicCollectionDetail` | `cursor`, `limit` | `/collections/[slug]` | Published collection & tenant only | Collection endpoint itself has no filter/sort params; collection-scoped filtering routes cleanly through `/api/v1/storefront/products?collection={slug}` |
| `/api/v1/storefront/search/suggestions` | `GET` | `PublicSearchSuggestion[]` | `q` (`2..80`), `limit` (`1..15`) | **Deferred to `8C.4`** | Tenant IP rate limiter (`429`) | Deferred (`8C.4`) |

## 3. Checkpoint 8C.1 — Typed Catalog Infrastructure & URL State Architecture

- **Normalized Discovery State (`apps/storefront/src/lib/storefront/catalog-state.ts`):** Defines `CatalogDiscoveryState` (`q`, `category`, `collection`, `attrs`, `minPricePaise`, `maxPricePaise`, `sort`, `cursor`, `limit`), `CATALOG_SORT_OPTIONS`, `getAvailableSortOptions(hasSearchQuery)`, and bounded limits (`DEFAULT_CATALOG_PAGE_SIZE = 12`, `MAX_CATALOG_PAGE_SIZE = 24`, matching `CategoryInputPolicy` limits).
- **Exact Monetary Parsing (`apps/storefront/src/lib/storefront/catalog-price.ts`):** Converts INR major-unit strings cleanly into exact integer `paise` (`parseMajorInrToPaise`) using pure string parsing and integer arithmetic (zero floating-point drift, handles `"0"`, rejects negatives, `>2` decimal places, and `MAX_SAFE_INTEGER` overflow) and formats clean major inputs/range labels (`formatPaiseToMajorInput`, `formatPaiseRangeLabel`).
- **URL Parsing, Validation & Deterministic Serialization (`apps/storefront/src/lib/storefront/catalog-url.ts`):**
  - Strictly enforces three boundaries: raw browser URL parameters -> `parseCatalogSearchParams` -> `CatalogDiscoveryState` -> `toBackendProductsQuery` (`buildStorefrontProductsQuery`). Raw browser query parameters are never forwarded directly to Spring Boot.
  - Blocks tenant override attempts (`tenantId`, `tenant_id`, `tenant`, `host`, `x-tenant-id`), explicitly flags & strips unsupported availability params (`availability`, `inStock`), rejects invalid sorts and `RELEVANCE` without `q`, normalizes/deduplicates multi-value `attr` tokens (`code:val1,val2`), preserves valid Unicode `q`, rejects malformed `%` encodings and reversed price ranges, caps `limit` (`1..24`) and attribute/value counts, and serializes deterministically (`serializeCatalogStateToSearchParams`, `buildCatalogHref`).
- **Filter Presentation & Cursor Transitions (`apps/storefront/src/lib/storefront/catalog-filters.ts`):**
  - `buildCatalogFacetModel` constructs collection, category, and dynamic attribute facet groups strictly from tenant backend contracts without inventing swatch colors, counts, or unsupported availability controls (`availabilitySupported: false`).
  - `applyCatalogFilterPatch`, `toggleAttributeFilterValue`, `removeCatalogFilterChip`, and `clearAllCatalogFilters` unconditionally reset `cursor: null` whenever criteria change, while `withCatalogCursor` preserves active criteria.
- **Request-Scoped Server Adapter (`apps/storefront/src/lib/storefront/catalog-products.ts`):** Uses `assertServerRuntime`, HMAC-signed `signedStorefrontGet` (`cache: "no-store"`), and explicit status classification (`OK`, `INVALID_QUERY` [`INVALID_CURSOR` | `INVALID_FILTERS`], `UNAVAILABLE`, `RATE_LIMITED` with `retryAfterSeconds`, and `ERROR`).
- **8C.1 Verification:**
  - `pnpm --filter @commerceos/storefront typecheck`, `pnpm lint`, `pnpm format:check`, `pnpm --filter @commerceos/storefront build` passed.
  - `apps/storefront` Vitest: `19` files / `89/89` passed (`catalog-url-state.test.ts` `7/7`, `catalog-products-server.test.ts` `3/3` MSW signed integration).
  - Live Spring Boot contract verification (`verify-8c1-backend-live.mjs`, `LIVE_8C1_BACKEND_CONTRACT_OK`): verified `PRICE_ASC` / `PRICE_DESC` ordering (`5` Kitroom, `4` Loomcraft, draft jersey excluded), `minPrice`/`maxPrice` paise bounds (`150000`–`300000` matched `2` products), 2-page keyset cursor continuation, HTTP `400` on cross-tenant and sort-mismatch cursor replay, HTTP `422` on `inStock=true` (`UNSUPPORTED_FILTER`) and `sort=RELEVANCE` without `q` (`SORT_REQUIRES_QUERY`).
- **Remaining Scope:** `8C.2` (`/products` route + cursor pagination UI), `8C.3` (filter sidebar, mobile filter drawer, sort select, active chips, empty-results recovery), and deferred `8C.4`–`8C.6`.
