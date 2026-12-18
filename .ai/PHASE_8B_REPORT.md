# Phase 8B Report — Home, Collections & Policy Pages (`8B.1`–`8B.3`)

- **Current Status:** Phase `8B.1`–`8B.3` implemented (`8B.1` CI-verified `5/5`; `8B.2` CI-verified `5/5`; `8B.3` Complete Locally & Ready to Commit/Push; `8B.4`–`8B.6` Explicitly Deferred).

| Checkpoint | Implementation | Tests | Git | CI | Status |
|---|---|---|---|---|---|
| 8B.1 | Complete | Passed (`13` files / `61/61` `@commerceos/storefront` Vitest tests including MSW HTTP integration; `83/83` workspace Vitest tests across `6` projects; live Spring Boot `V061` contract smoke; `pnpm typecheck`, `pnpm lint`, `pnpm format:check`, `pnpm build`) | Pushed (`6e46ab7`, clock fix `9e38b84`) | Passed (`5/5` CI `50301442897`) | Closed |
| 8B.2 | Complete | Passed (`14` files / `66/66` `@commerceos/storefront` Vitest tests; `88/88` workspace Vitest tests across `6` projects; `pnpm typecheck`, `pnpm lint`, `pnpm format:check`, `pnpm build` `6/6`; Playwright Chromium verified `0px` overflow across `320px/360px/390px/768px/1024px/1440px`, `0` CSP violations, decoded BFF media images, empty-storefront fallback, and `6` inspected screenshots under `docs/evidence/phase-8b/8b2-*.png`) | Pushed (`4c9fe27`) | Passed (`5/5` CI `50306479624`) | Closed |
| 8B.3 | Complete | Passed (`15` files / `71/71` `@commerceos/storefront` Vitest tests; `93/93` workspace Vitest tests across `6` projects; `pnpm openapi:check`, `pnpm peers check`, `pnpm typecheck`, `pnpm lint`, `pnpm build` `6/6`, `pnpm audit --audit-level=high`; live Spring Boot `V061` + `next start` + Playwright `LIVE_8B3_ACCEPTANCE_OK` with true HTTP `404` on cross-tenant/missing/invalid slugs & tampered cursors, concurrent multi-tenant burst, outage recovery, authenticated navigation, `0px` overflow at `320px`/`360px`/`1440px`, `0` CSP violations, and `7` visually inspected screenshots under `docs/evidence/phase-8b/8b3-*.png`) | Pending | Pending | Ready to Commit |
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
- **Commit & CI:** Committed `8B.1` (`6e46ab7`) plus date-clock test fix (`9e38b84`), verified `5/5` remote GitHub Actions jobs (`50301442897`).

## 8B.2 — Premium Editorial Homepage

- **Reusable Catalog Cards & Grids (`apps/storefront/src/components/catalog/`):**
  - `ProductCard.tsx` & `ProductGrid.tsx`: `4/5` `MediaFrame` (`loading="eager"` on top row, `"lazy"` below, missing-image `ImageOff` fallback), minor-unit INR `PriceDisplay` with exact/compare-at/range (`From ₹...`) formatting, category eyebrow, responsive 2-to-4-column commerce grid, and safe `prefetch={false}` links to `/products/{slug}` without fabricating discounts, stock counts, or wishlists.
  - `CollectionCard.tsx` & `CollectionGrid.tsx`: domain-neutral editorial collection cards with initial monogram frame, description line-clamp, and validated `/collections/{slug}` destination.
- **Editorial Homepage Composition (`apps/storefront/src/components/home/`, `src/app/page.tsx`, `src/app/loading.tsx`, `src/lib/storefront/ssr-shell.ts`):**
  - Composes `AnnouncementStrip`, `HeroSection` (suppressing duplicate merchant kicker when `heading` equals `merchantName`), `FeaturedCollectionsSection`, `FeaturedProductsSection`, `EditorialSection` (`TRUST_POLICY_STRIP`), and fallback hero inside `HomeSectionRenderer` in server `position` order, omitting `FOOTER` inside `<main>` so `StorefrontFooter` stays singular.
  - `src/app/page.tsx` runs `resolveSsrShopperSession` and `fetchStorefrontHomepage` in parallel via `Promise.all` (`cache: "no-store"`), preserving CSP `x-nonce` theme scoping, `noindex, nofollow`, and neutral unknown/error states.
- **Verification & Visual Evidence (`docs/evidence/phase-8b/8b2-*.png`):**
  - Passed `14` files / `66/66` `@commerceos/storefront` Vitest tests (`home-editorial.test.tsx` `5/5`, `88/88` workspace Vitest across `6` projects), `pnpm peers check`, `pnpm format:check`, `pnpm lint`, `pnpm typecheck`, and `pnpm build` (`6/6`).
  - Verified in Playwright Chromium against production `next start` + Spring Boot `V061` + BFF PNG media proxy across `[320, 360, 390, 768, 1024, 1440]` with `0px` horizontal overflow, `0` CSP violations, decoded BFF media images, and inspected all `6` captures (`8b2-kitroom-home-desktop-1440.png`, `8b2-kitroom-home-mobile-360.png`, `8b2-kitroom-home-mobile-320.png`, `8b2-loomcraft-home-desktop-1440.png`, `8b2-loomcraft-home-mobile-390.png`, `8b2-empty-storefront.png`).
- **Commit & CI:** Committed `8B.2` (`4c9fe27`), verified `5/5` remote GitHub Actions jobs (`50306479624`).

## 8B.3 — Collection Discovery & Collection Pages (`/collections`, `/collections/[slug]`)

### 1. Architecture & Components Delivered

- **App Router Pages (`apps/storefront/src/app/collections/page.tsx`, `src/app/collections/[slug]/page.tsx`):**
  - Dynamic SSR routes (`export const dynamic = "force-dynamic"`, `cache: "no-store"`) resolving tenant host, SSR shopper session (`resolveSsrShopperSession`), and backend collection contracts in parallel (`Promise.all`).
  - Validates collection slugs locally (`normalizeContentSlug`) and rejects malformed/invalid slugs, unknown stores, unpublished collections, cross-tenant slugs, and invalid pagination cursors (`404`) cleanly without leaking tenant metadata.
  - Preserves CSP `x-nonce` theme scoping, `noindex, nofollow` metadata, neutral `UnavailableStoreView` on 404, and `StorefrontServiceErrorView` (`5xx`/outage) without misrepresenting backend outages as empty catalogs.
- **Next.js 16 True HTTP `404` Resolution Fix (`next.config.ts`, `layout.tsx`, `page.tsx`, route boundaries):**
  - Enabled `htmlLimitedBots: /.*/` in `next.config.ts` and removed streaming `<Suspense>` `loading.tsx` / redundant child `[slug]` `error.tsx` & `not-found.tsx` wrappers so `notFound()` in `generateMetadata()` and `Page` aborts HTML streaming before emitting `200`, returning genuine HTTP `404` status (`<!DOCTYPE html><html id="__next_error__">`) across `/`, `/collections`, `/collections/[slug]`, and `/[...slug]`.
- **Views (`apps/storefront/src/components/catalog/CollectionsIndexView.tsx`, `CollectionDetailView.tsx`):**
  - `CollectionsIndexView`: Editorial breadcrumb (`Home / Collections`), tenant-neutral eyebrow/heading, `CollectionGrid`, empty collection index state, and keyset cursor continuation (`More collections` / `Reset pagination`).
  - `CollectionDetailView`: Breadcrumb (`Home / Collections / {Collection}`), collection heading & optional description, responsive `ProductGrid` (`2` columns mobile -> `4` columns desktop) rendering decoded BFF `/api/v1/storefront/media/{uuid}` images (`MediaFrame`), missing-image fallback, minor-unit INR pricing (`PriceDisplay`), keyset cursor pagination (`Load more items`), and clean empty-collection state without fake items or `8C` filters/sorting.

### 2. Golden Journeys (`A`–`L`) & Acceptance Matrix

| Check / Journey | Scope & Evidence | Outcome |
|---|---|---|
| Component & Unit Tests (`collections-routes.test.tsx`) | `5/5` tests covering `/collections` index, empty index, `/collections/[slug]` breadcrumb & INR pricing & pagination CTA, empty collection detail, and Loomcraft multi-tenant isolation (`15` files / `71/71` storefront, `93/93` workspace) | Passed |
| Journeys `A–E`, `K–L` (Browser Navigation, SSR Auth & Reload) | Authenticated Kitroom shopper (`Asha QA`) starts on `/`, navigates to `/collections/field-essentials`, reloads without guest flash, uses browser back, navigates `/collections`, `/collections/sideline-archive-empty`, `/collections/nonexistent-collection` (`404`), and Loomcraft `/collections/natural-canvas` (`0` CSP violations) | Passed |
| Journeys `F–I` (Isolation, Invalid Inputs & Concurrency) | Cross-tenant `kitroom/collections/natural-canvas` -> `404`, `loomcraft/collections/field-essentials` -> `404`, `unknown/collections/field-essentials` -> `404`, `/collections/invalid..slug` -> `404`, `/collections/BAD!` -> `404`, `/collections?cursor=tampered-cursor` -> `404`, 6-way concurrent Kitroom/Loomcraft burst isolated cleanly | Passed |
| Journey `J` (Outage & Recovery) | Simulated backend `503` on `/collections/field-essentials` renders `StorefrontServiceErrorView` (`Storefront temporarily unavailable`), followed by clean `200` recovery | Passed |
| Visual Evidence (`docs/evidence/phase-8b/8b3-*.png`) | Inspected all `7` Playwright captures (`8b3-kitroom-collections-desktop-1440.png`, `8b3-kitroom-collections-mobile-360.png`, `8b3-kitroom-collection-detail-desktop-1440.png`, `8b3-kitroom-collection-detail-mobile-320.png`, `8b3-loomcraft-collection-detail-desktop.png`, `8b3-empty-collection.png`, `8b3-missing-collection.png`); `0px` horizontal overflow at `320px`/`360px`/`1440px` | Passed |
| Database & Backups Integrity | PostgreSQL verified read-only at `61` migrations (`061` / `V061`) and `80` `FORCE RLS` tables; backups `commerceos-pre-7d6-v055-20261216.sql` (`1001642` B) and `commerceos-pre-7e6-v059-20261217.sql` (`537525` B) preserved untouched | Passed |
| Deferred Boundaries Respected | `8B.4`–`8B.6` (policy pages, rich-text sanitization, full demo asset library), `8C` (filters/sorting/search), `8D` (PDP), `8E` (cart/checkout), `8F` (account), `8G` (WCAG/perf closure) remain unimplemented | Deferred |

- **Next Action:** Run final formatting check, commit and push `8B.3`, verify remote CI (`5/5`), and stop prior to `8B.4`.
