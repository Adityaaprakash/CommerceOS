# Phase 8B Report — Home, Collections & Policy Pages (`8B.1`–`8B.3`)

- **Current Status:** Implementing Phase `8B.1`–`8B.3` sequentially (`8B.1` Complete Locally & Ready to Commit; `8B.2`–`8B.3` Pending; `8B.4`–`8B.6` Explicitly Deferred).

| Checkpoint | Implementation | Tests | Git | CI | Status |
|---|---|---|---|---|---|
| 8B.1 | Complete | Passed (`13` files / `61/61` `@commerceos/storefront` Vitest tests including MSW HTTP integration; `83/83` workspace Vitest tests across `6` projects; live Spring Boot `V061` contract smoke; `pnpm typecheck`, `pnpm lint`, `pnpm format:check`, `pnpm build`) | Pending | Pending | Ready to Commit |
| 8B.2 | Pending | | | | |
| 8B.3 | Pending | | | | |
| 8B.4 | Deferred | | | | |
| 8B.5 | Deferred | | | | |
| 8B.6 | Deferred | | | | |

## 8B.1 — Storefront Content Infrastructure

### 1. Authoritative Contract-to-Consumer Matrix (`StorefrontController` / `@commerceos/api-client`)

| Backend Endpoint | Generated DTO | Frontend Consumer | Publication & Tenant Rules | Deferred / Omitted Schema Capabilities |
|---|---|---|---|---|
| `GET /api/v1/storefront/config` | `StorefrontConfigResponse` | Shell header/footer/theme + fallback hero adapter | Active tenant domain, published `ThemeStatus`, `publishedPageSlugs` excluding `home` | Theme branding validated strictly (`#RRGGBB`, `GEIST/INTER/SYSTEM`) |
| `GET /api/v1/storefront/pages/{slug}` | `StorefrontPageResponse` | `fetchPublishedStorefrontPage`, `fetchStorefrontHomepage` (`/`) | Published pages only (`PageStatus.PUBLISHED`), slug normalized `[a-z0-9-]+`, validated section props (`ANNOUNCEMENT`, `HERO`, `FEATURED_COLLECTIONS`, `NEW_ARRIVALS`, `TRUST_POLICY_STRIP`, `FOOTER`) | `HERO` contract (`heading`, `subheading`, `ctaLabel`, `ctaHref`) has no hero image field; policy rich-text rendering deferred to `8B.4` |
| `GET /api/v1/storefront/collections` | `PublicCollectionPage` (`PublicCollectionSummary`) | `fetchPublishedCollections`, homepage sections, `/collections` | Published collections only, bounded keyset pagination (`limit <= 24`, signed cursor) | `PublicCollectionSummary` has no cover image URL; cards render editorial typography cleanly |
| `GET /api/v1/storefront/collections/{slug}` | `PublicCollectionDetail` | `fetchPublishedCollectionDetail`, `/collections/[slug]` | Published collection & ordered published products belonging to collection/tenant | Advanced catalog filters/facets/sorting deferred to `8C` |
| `GET /api/v1/storefront/products` | `PublicProductPage` (`PublicProductCard`) | `fetchPublishedProducts`, homepage arrivals | `ProductStatus.PUBLISHED` only, non-zero active variants + verified media, integer `paise` bounds | `PublicProductCard` has no variant stock counts or wishlist state; PDP `/products/[slug]` deferred to `8D` |
| `GET /api/v1/storefront/media/{mediaId}` | Raw verified binary (`jpeg`/`png`) | `adaptStorefrontMedia` (`<img>` inside `MediaFrame`, bypassing `/_next/image`) | Tenant-scoped BFF proxy (`no-store`, `default-src 'none'`), strict UUID + MIME check | Bypasses Next.js image optimizer intentionally to avoid SSRF and cross-tenant media caching |

### 2. Modules Delivered

- **Data Access & Adapters (`apps/storefront/src/lib/storefront/`):**
  - `content-types.ts`, `content-errors.ts` (distinguishes `NOT_FOUND`, `UNAVAILABLE` unknown/unpublished store, and `ERROR` outage without turning outages into empty catalogs), `media.ts` (strict UUID + `/api/v1/storefront/media/{uuid}` + verified JPEG/PNG validation), `presentation.ts` (`adaptPageSections`, `adaptCollectionCard`, `adaptProductCard`, `adaptProductPriceSummary` with minor-unit INR formatting, range pricing, valid `compareAtPaise`, and zero fake discounts/stock), `request-helper.ts`, `content.ts` (`Promise.all` parallel `pages/home` + bounded collections + bounded products), `collections.ts`, `products.ts`.
  - Hardened `sanitizeStorefrontHref` in `apps/storefront/src/lib/navigation/storefront-navigation.ts` against `/api/`, `/actuator`, `/\\`, `://`, `%2e`, `%5c`, and percent-decoded traversal.
- **Loading & Empty States (`apps/storefront/src/components/storefront/StorefrontStates.tsx`):**
  - `StorefrontCatalogSkeleton` (`role="status"`, `aria-busy="true"`, `4/5` aspect-ratio placeholders) and `StorefrontEmptyCatalogState` (safe CTA filtering).
- **Fixtures & Tests (`src/__tests__/fixtures/storefront-fixtures.ts`, `storefront-content.test.ts`, `storefront-states.test.tsx`):**
  - Verified MSW `3.0.8` HTTP signing, two-tenant concurrent isolation, unsupported section omission, URL/media sanitization, fixture non-import guarantee in production modules, and live Spring Boot `V061` contract parity.
- **Next Action:** Commit, push, and verify remote CI (`5/5`) for `8B.1`, then implement `8B.2` (editorial homepage at `/`).
