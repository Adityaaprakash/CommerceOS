# Phase 8B Report — Home, Collections & Policy Pages (`8B.1`–`8B.6`)

- **Current Status:** Phase **8B Complete & Closed Locally (`8B.1`–`8B.5` Committed, Pushed & CI-Verified `5/5`; `8B.6` Final Consolidated Verification & Zero-Overlay Acceptance Complete — Ready for Closure Push/CI Gate)**.
- **Scope Boundary:** Phase `8B` implements the public storefront content infrastructure, editorial homepage (`/`), collection discovery routes (`/collections`, `/collections/[slug]`), policy/informational pages (`/pages/[slug]`), seller & grievance disclosures, reproducible non-prod demo seeding with MinIO-backed derivatives, and `/storefront-theme.css` CSP navigation closure. Phases `8C` (`/products`, catalog search/filtering), `8D` (PDP), `8E` (cart/checkout), `8F` (shopper account), and `8G` (WCAG/SEO/performance optimization) remain deferred.

## 1. Checkpoint Progress Matrix (`8B.1`–`8B.6`)

| Checkpoint | Implementation | Tests & Build Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8B.1 | Complete | `61/61` storefront Vitest (`13` files, MSW signed transport), `83/83` workspace Vitest, live Spring Boot `V061` smoke, `typecheck`/`lint`/`format:check`/`build` | `6e46ab7`, `9e38b84` | `50301442897` (`5/5` Passed) | Closed |
| 8B.2 | Complete | `66/66` storefront Vitest (`14` files), `88/88` workspace Vitest, `6/6` build, Chromium `0px` overflow (`320px`–`1440px`), `0` CSP violations, `6` `8b2-*.png` captures | `4c9fe27` | `50306479624` (`5/5` Passed) | Closed |
| 8B.3 | Complete | `71/71` storefront Vitest (`15` files), `93/93` workspace Vitest, `openapi:check`, `peers check`, `6/6` build, `LIVE_8B3_ACCEPTANCE_OK` true HTTP `404`s, `7` `8b3-*.png` captures | `b036746` | `50316158669` (`5/5` Passed) | Closed |
| 8B.4 | Complete | `78/78` storefront Vitest (`17` files), `LIVE_8B4_ACCEPTANCE_OK` Chromium XSS inertness & `parse5@8.1.1` AST sanitization, `0` CSP violations, `5` `8b4-*.png` captures | `be2304f` | `50457333520` (`5/5` Passed) | Closed |
| 8B.5 | Complete | `DevDemoSeedersIntegrationTest` (`2/2`), `TenancyEndToEndIntegrationTests` (`5/5`), `CatalogAndStorefrontSearchIntegrationTest` passed, Spotless/Checkstyle clean, `79/79` storefront Vitest (`17` files), zero-overlay `LIVE_8B5_8B6_ZERO_OVERLAY_OK`, `6` `8b5-*.png` captures | `f191076` | `50465153162` (`5/5` Passed) | Closed |
| 8B.6 | Complete | Consolidated `openapi:check` (`OpenApiContractSyncTest` `1/1` + `@hey-api/openapi-ts`), `format:check`, `peers check`, `typecheck` (`6/6`), `lint`, `test` (`101/101` workspace Vitest across `22` files / `6` projects), `build` (`6/6`), `audit --audit-level=high`, `git diff --check`, read-only PG `V061` (`61` migrations / `80` `FORCE RLS`), SQL backups intact | Pending Closure Push | Pending Closure CI | Ready to Push |

## 2. Authoritative Backend Contracts & Data-Access Matrix (`StorefrontController` / `@commerceos/api-client`)

| Backend Endpoint | Generated DTO | Frontend Consumer | Publication & Tenant Rules | Deferred / Omitted Schema Capabilities |
|---|---|---|---|---|
| `GET /api/v1/storefront/config` | `StorefrontConfigResponse` | Shell header/footer/theme, `/storefront-theme.css`, fallback hero, seller/grievance disclosures | Active tenant domain, published `ThemeStatus`, `publishedPageSlugs` excluding `home` | Strict `#RRGGBB` + `GEIST/INTER/SYSTEM` validation; no custom CSS/JS injection |
| `GET /api/v1/storefront/pages/{slug}` | `StorefrontPageResponse` | `fetchPublishedStorefrontPage`, `fetchStorefrontHomepage` (`/`), `fetchStorefrontContentPage` (`/pages/[slug]`) | `PageStatus.PUBLISHED` only, normalized slug `[a-z0-9-]+`, `home` excluded from `/pages/[slug]` | Safe block presentation (`ANNOUNCEMENT`, `HERO`, `FEATURED_COLLECTIONS`, `NEW_ARRIVALS`, `TRUST_POLICY_STRIP`, rich-text markdown/HTML); unsupported sections omitted safely |
| `GET /api/v1/storefront/collections` | `PublicCollectionPage` (`PublicCollectionSummary`) | `fetchPublishedCollections`, homepage collections, `/collections` | `CollectionStatus.PUBLISHED` only, keyset cursor pagination (`limit <= 24`, signed cursor `400`->`404`) | No collection cover image field in `PublicCollectionSummary`; monogram fallback renders uniformly |
| `GET /api/v1/storefront/collections/{slug}` | `PublicCollectionDetail` | `fetchPublishedCollectionDetail`, `/collections/[slug]` | Published collection & published products owned by resolved tenant only | Catalog search, facets, and sorting deferred to Phase `8C` |
| `GET /api/v1/storefront/products` | `PublicProductPage` (`PublicProductCard`) | `fetchPublishedProducts`, homepage arrivals | `ProductStatus.PUBLISHED` only, active `INR` paise variants + `weightG > 0` + published media | PDP (`/products/[slug]`), variant selection, cart/checkout deferred to `8D`/`8E` |
| `GET /api/v1/storefront/media/{mediaId}` | Binary derivative (`image/jpeg`, `image/png`) | `adaptStorefrontMedia` via `MediaFrame` (`<img>`) | Tenant-scoped BFF proxy (`no-store`, `default-src 'none'`), UUID + MIME check | Bypasses Next.js image optimizer intentionally to prevent SSRF and cross-tenant media caching |

## 3. Storefront Content, Editorial Homepage & Collection Routes (`8B.1`–`8B.3`)

- **Data-Access & State Architecture (`apps/storefront/src/lib/storefront/`):** Request-scoped server clients (`cache: "no-store"`, HMAC-signed `X-Internal-Tenant-Host`, strict `server-only` guards) distinguish `NOT_FOUND` (missing content), `UNAVAILABLE` (unknown/unpublished tenant -> HTTP `404`), and `ERROR` (`StorefrontServiceErrorView` outage state without misrepresenting failures as empty catalogs). Monetary values preserve exact integer minor units (`INR` `paise`) via `@commerceos/ui` `PriceDisplay` with optional `compareAtPaise` strikeout and `From ₹...` range presentation without fabricated discounts or inventory counts.
- **Editorial Homepage (`/`, `HomeSectionRenderer.tsx`, `StorefrontHome.tsx`):** Server-rendered `AnnouncementStrip`, `HeroSection`, `FeaturedCollectionsSection` (`CollectionCard` / `CollectionGrid`), `FeaturedProductsSection` (`ProductCard` / `ProductGrid` with 4:5 `MediaFrame`), and `EditorialSection` (`TRUST_POLICY_STRIP`), omitting `FOOTER` sections inside `<main>`. Supports different merchant categories seamlessly without tenant hardcoding.
- **Collection Discovery (`/collections`, `/collections/[slug]`):** SSR breadcrumb (`Home / Collections / ...`), responsive product grids, empty-collection presentation (`No published products in this collection yet`), validated cursor pagination, and genuine HTTP `404` status (`htmlLimitedBots: /.*/`, `force-dynamic`, metadata pre-validation) for unknown, draft, malformed, invalid-cursor, or cross-tenant slugs.

## 4. Dynamic Policy Pages & Rich-Text Security (`8B.4`)

- **SSR Policy Route (`apps/storefront/src/app/pages/[slug]/page.tsx`, `src/lib/storefront/pages.ts`, `page-presentation.ts`):** Normalizes slugs (`normalizeContentSlug`), blocks reserved `home` slug (`404`), resolves `PublishedStorefrontShell` + authenticated session in parallel (`Promise.all`), and renders `PolicyPageView`. Footer links respect `footer.showPolicyLinks` and omit unconfigured pages.
- **WHATWG `parse5@8.1.1` AST Sanitizer (`src/lib/storefront/rich-text.ts`, `src/components/content/RichTextRenderer.tsx`):** Parses HTML fragments with spec-compliant `parse5` (no regex HTML filtering, zero `dangerouslySetInnerHTML`) plus structured Markdown-lite blocks into frozen AST nodes rendered natively via React primitives. Drops `<script>`, `<style>`, `<svg>`, `<math>`, `<iframe>`, `<object>`, `<embed>`, `<template>`, `<form>`, and `<input>` subtrees completely; strips `id`, `name`, `style`, `class`, and `on*` event attributes; validates `href` strictly (`sanitizeStorefrontHref` plus approved `https:`/`mailto:`/`tel:` policy links with `rel="noopener noreferrer"`); and prevents DOM clobbering. Verified inert in live headless Chromium (`window.__xssExecuted !== true`, zero scripts/iframes/handlers in rendered DOM).

## 5. Seller & Grievance Disclosures

- Rendered strictly from persisted `StorefrontConfigResponse.merchant` fields via `SellerDisclosure.tsx` and `GrievanceInformation.tsx` alongside policy content on `/pages/[slug]` and summarized in `StorefrontFooter.tsx`.
- Displays `displayName`, `legalName`, `supportEmail`, `supportPhone`, `grievanceOfficerName`, and `grievanceOfficerContact` only when configured by the tenant; missing fields render truthful unavailability copy without fabricating GSTINs, physical addresses, or statutory compliance guarantees. All demo merchant disclosures explicitly declare themselves as synthetic demonstration fixtures and do not close pending India CA/GST/DPDP (`R-05`) legal reviews.

## 6. Reproducible Non-Production Demo Seeders & Original Asset Provenance (`8B.5`)

- **Profile Isolation:** `DevDemoTenantSeeder`, `DevDemoStorefrontSeeder`, and `DevDemoCatalogSeeder` are strictly gated under `@Profile("local & !prod & !worker")` and `@ConditionalOnProperty` (`IllegalStateException` guard on `prod` active profile or disabled flag). Verified clean in `DevDemoSeedersIntegrationTest`.
- **Two Independent Reference Merchants:**
  - **Kitroom Apparel (`kitroom.commerceos.local`):** Fictional sportswear merchant (`EDITORIAL_DEFAULT`, `#171717` charcoal accent, `GEIST`, `Precision Built for the Touchline`), 3 collections (published `field-essentials` [5 products], published empty `sideline-seasonal-archive` [0 products], draft `unreleased-tunnel-pack`), 6 products (5 published passing `RealProductPublicationReadiness` + 1 preserved `DRAFT`), 6 policy/info pages (`about`, `shipping-and-delivery`, `returns-and-refunds`, `privacy-policy`, `terms-and-conditions`, `seller-information`), fictional grievance officer `Aarav Kulkarni (Demo Officer)`.
  - **Loomcraft Goods (`loomcraft.commerceos.local`):** Fictional linen/canvas lifestyle merchant (`WARM_CRAFT`, `#0F4C5C` teal accent, `INTER`, `Tactile Objects for Everyday Craft`), 2 collections (published `natural-canvas` [4 products], draft `atelier-seasonal-draft`), 5 products (4 published + 1 preserved `DRAFT`), 6 independent policy/info pages, fictional grievance officer `Meera Nair (Demo Officer)`. Zero Kitroom terminology or assets appear on Loomcraft.
- **Asset Provenance (`DemoStudioImageRenderer.java`):** Generates 9 original, studio-lit `640x800` (4:5) geometric product illustrations programmatically via JDK `Graphics2D` (training top, shell jacket, movement shorts, crew socks, kit duffel, utility apron, canvas tote, woven table runner, cushion cover). Contains zero external hotlinks, zero third-party photography, and zero club crests/trademarks.

## 7. Real Media Storage & Publication Pipeline (`SafeImageProcessor` + MinIO)

- `DevDemoCatalogSeeder` encodes each rendered `640x800` illustration and passes bytes through `SafeImageProcessor.validateAndSanitize` (`quarantineKey` + `StorageBucketPurpose.MEDIA` derivative persistence via `StoragePort` in MinIO), persisting exact `checksum`, `verifiedContentType` (`image/jpeg`), `verifiedSizeBytes`, `derivativeWidth=640`, and `derivativeHeight=800` cleanly inside PG `product_images` (`V016` constraints satisfied).
- Live storefront pages request `/api/v1/storefront/media/{uuid}` through the HMAC-signed BFF without public S3 bucket credentials, decoding cleanly to `640x800` in Chromium and rejecting cross-tenant media requests (`kitroom` requesting `loomcraft` media UUID) with HTTP `404`.

## 8. Visual Evidence Inventory (`docs/evidence/phase-8b/` — 24 Inspected Captures)

| Checkpoint | Screenshot Artifacts | Visual Verification Focus |
|---|---|---|
| 8B.2 (6) | `8b2-kitroom-home-desktop-1440.png`, `8b2-kitroom-home-mobile-320.png`, `8b2-kitroom-home-mobile-360.png`, `8b2-loomcraft-home-desktop-1440.png`, `8b2-loomcraft-home-mobile-390.png`, `8b2-empty-storefront.png` | Editorial homepage hierarchy, Kitroom vs Loomcraft isolation, `320px`/`360px`/`390px`/`1440px` framing, empty storefront state |
| 8B.3 (7) | `8b3-kitroom-collections-desktop-1440.png`, `8b3-kitroom-collections-mobile-360.png`, `8b3-kitroom-collection-detail-desktop-1440.png`, `8b3-kitroom-collection-detail-mobile-320.png`, `8b3-loomcraft-collection-detail-desktop.png`, `8b3-empty-collection.png`, `8b3-missing-collection.png` | `/collections` index, `/collections/[slug]` 2->4 col grid, INR paise formatting, empty archive state, neutral missing store/collection 404 |
| 8B.4 (5) | `8b4-kitroom-policy-desktop.png`, `8b4-kitroom-policy-mobile-360.png`, `8b4-loomcraft-policy-desktop.png`, `8b4-seller-disclosures.png`, `8b4-missing-policy.png` | `/pages/[slug]` typography, mobile 360px list/table wrapping, Seller & Grievance cards, neutral 404 missing policy |
| 8B.5 (6) | `8b5-kitroom-home-real-desktop-1440.png`, `8b5-kitroom-home-real-mobile-360.png`, `8b5-kitroom-collection-real-desktop.png`, `8b5-loomcraft-home-real-desktop-1440.png`, `8b5-loomcraft-collection-real-desktop.png`, `8b5-kitroom-policy-real-desktop.png` | Zero-overlay persisted PG + MinIO `640x800` product renders, 4-col footer without duplicate policy links, top-pinned header, `Asha QA` SSR header & `#171717`/`#0F4C5C` accent fidelity |

## 9. Golden Acceptance Journeys (`A`–`P`) Results

| Journey | Requirement | Execution Evidence & Outcome |
|---|---|---|
| A | Kitroom homepage renders actual persisted content | Verified zero-overlay live `kitroom.commerceos.local/` (`LIVE_8B5_8B6_ZERO_OVERLAY_OK`), hero/collections/5 products + MinIO media rendered (`8b5-kitroom-home-real-desktop-1440.png`) |
| B | Loomcraft homepage renders independent content | Verified zero-overlay `loomcraft.commerceos.local/` (`#0F4C5C`, `Tactile Objects for Everyday Craft`, 4 products, zero `Kitroom` text; `8b5-loomcraft-home-real-desktop-1440.png`) |
| C | Homepage collection links navigate correctly | Clicked `/collections/field-essentials` from Kitroom `/` cleanly in Chromium + footer policy `<Link>` transition to `/pages/returns-and-refunds` (`0` CSP violations) |
| D | Direct collection URL and refresh work | Direct `page.goto` & `page.reload()` on `/collections/field-essentials` & `/collections/natural-canvas` (`200`, authenticated banner preserved) |
| E | Empty collection & missing media handled gracefully | Live empty archive `/collections/sideline-seasonal-archive` renders explicit empty state; missing media `ImageOff` fallback verified in `collections-routes.test.tsx` & `home-editorial.test.tsx` |
| F | Unpublished products, collections & pages inaccessible | Live HTTP `404` on `/collections/unreleased-tunnel-pack`, `/collections/atelier-seasonal-draft`, reserved `/pages/home`, and draft product exclusion (`kitroom-home-match-jersey` / `loomcraft-heavyweight-canvas-tote` remain `DRAFT`) |
| G | Cross-tenant content requests disclose nothing | Live HTTP `404` on `kitroom/collections/natural-canvas`, `loomcraft/collections/field-essentials`, cross-tenant policy slug & cross-tenant MinIO `/api/v1/storefront/media/{uuid}`; 6-way concurrent burst isolated |
| H | Malicious content, URLs & slugs rejected or inert | Invalid slugs (`/collections/BAD!`) `404`; `parse5` rich-text XSS payloads verified inert in live Chromium (`LIVE_8B4_ACCEPTANCE_OK` & `policy-pages.test.tsx`); unsafe URLs rejected by `sanitizeStorefrontHref` |
| I | Mobile browsing has zero horizontal overflow | Verified `scrollWidth <= clientWidth` across `320px`, `360px`, `390px`, `768px`, `1024px`, `1440px` on Kitroom `/`, `/collections/field-essentials`, and `/pages/shipping-and-delivery` |
| J | Backend outage & recovery behave cleanly | Outage Next server pointed at closed port renders `Storefront temporarily unavailable` (`StorefrontServiceErrorView`) without showing an empty catalog; healthy server recovers cleanly |
| K | Production CSP remains enforced | Strict `script-src 'self' 'nonce-...' 'strict-dynamic'` and `style-src 'self' 'nonce-...'`; `/storefront-theme.css` eliminates RSC soft-nav nonce mismatch; `0` Chromium CSP violations (`LIVE_8B5_8B6_ZERO_OVERLAY_OK`) |
| L | Authenticated SSR navigation preserves shopper state | Signed-in shopper `Asha QA` (`cos_shopper` `Path=/` `HttpOnly` + `cos_shopper_csrf`) preserved across `/`, `/collections/field-essentials` reload, and `/pages/returns-and-refunds` without Guest flash |
| M | Published policy pages render correctly | All 6 persisted Kitroom & Loomcraft `/pages/{slug}` routes return SSR `200`, accurate markdown headings/lists/links, and breadcrumbs (`8b5-kitroom-policy-real-desktop.png`) |
| N | Seller disclosures reflect merchant configuration | Kitroom (`Kitroom Apparel Pvt. Ltd. (Demo)`, `Aarav Kulkarni (Demo Officer)`) & Loomcraft (`Loomcraft Goods Pvt. Ltd. (Demo)`, `Meera Nair (Demo Officer)`) verified live; omitted-field fallback verified in `policy-pages.test.tsx` |
| O | Actual media resolves through storage & publication infra | Every product `<img>` decodes to `640x800` JPEG from MinIO via `/api/v1/storefront/media/{uuid}`; `DevDemoSeedersIntegrationTest` verifies `RealProductPublicationReadiness` and stored bytes > 1 KB |
| P | Demo seeding is reproducible & idempotent | Verified double-execution inside `DevDemoSeedersIntegrationTest` AND multiple live boots against persistent `commerceos-postgres`: exact row counts preserved (`kitroom`: `3/6/6/5/7`, `loomcraft`: `2/5/5/4/7`) |

## 10. Requirement-to-Evidence Acceptance Matrix

| Phase 8B Requirement | Code / Module Evidence | Automated / Live Gate | Result |
|---|---|---|---|
| Typed tenant-aware storefront data layer (`no-store`) | `src/lib/storefront/{content,collections,products,pages,media,presentation}.ts` | `storefront-content.test.ts` (7/7), `policy-pages-server.test.ts` (1/1) | Passed |
| White-label domain-neutral homepage & grids | `HeroSection.tsx`, `StorefrontHome.tsx`, `ProductCard.tsx`, `CollectionCard.tsx` | `home-editorial.test.tsx` (5/5), Kitroom + Loomcraft live verification | Passed |
| Collection discovery routes with true HTTP 404 | `src/app/collections/{page.tsx,[slug]/page.tsx}`, `htmlLimitedBots: /.*/` | `collections-routes.test.tsx` (5/5), live HTTP 404 checks | Passed |
| Policy pages + non-regex AST sanitization | `src/app/pages/[slug]/page.tsx`, `src/lib/storefront/rich-text.ts` (`parse5@8.1.1`) | `policy-pages.test.tsx` (6/6), Chromium live XSS inertness | Passed |
| Footer deduplication & layout refinement | `src/components/layout/StorefrontFooter.tsx` | `navigation-layout.test.tsx` (5/5), live Chromium visual inspection | Passed |
| Strictly scoped non-prod demo seeders + MinIO media | `DevDemo{Tenant,Storefront,Catalog}Seeder.java`, `DemoStudioImageRenderer.java` | `DevDemoSeedersIntegrationTest` (2/2), MinIO `StoragePort` checks | Passed |
| Zero CSP violation across RSC soft navigation | `src/app/storefront-theme.css/route.ts`, `csp.ts`, `theme-stylesheet.ts` | `csp-security.test.tsx` (5/5), `LIVE_8B5_8B6_ZERO_OVERLAY_OK` (`0` CSP violations) | Passed |

## 11. Final Regression & Verification Summary

Executed post-`f191076` across the complete workspace:

- `pnpm openapi:check`: Passed (`OpenApiContractSyncTest` `1/1`, `@hey-api/openapi-ts` `0` drift against `openapi.json` and `types.gen.ts`).
- `pnpm format:check`: Passed (`All matched files use Prettier code style!`).
- `pnpm -r peers check`: Passed (`No peer dependency issues found`).
- `pnpm typecheck`: Passed across `6/6` projects (`packages/ui`, `packages/api-client`, `packages/validation`, `apps/storefront`, `apps/merchant-dashboard`, `apps/platform-admin`).
- `pnpm lint`: Passed (`0` ESLint errors/warnings).
- `pnpm test`: **`101/101` Vitest tests passed across `22` files and `6` projects**:
  - `packages/api-client`: `7/7` (`1` file)
  - `packages/validation`: `7/7` (`1` file)
  - `packages/ui`: `5/5` (`1` file)
  - `apps/storefront`: `79/79` (`17` files)
  - `apps/merchant-dashboard`: `2/2` (`1` file)
  - `apps/platform-admin`: `1/1` (`1` file)
- `pnpm build`: Passed across `6/6` projects (`Next.js 16.4.6` Turbopack storefront routes including `/`, `/collections`, `/collections/[slug]`, `/pages/[slug]`, `/storefront-theme.css`, plus `Vite 8.4.0` admin & dashboard builds).
- `pnpm audit --audit-level=high`: Exit `0` (zero high/critical advisories; `2` low/moderate transitive advisories below threshold).
- Backend Targeted & CI Verification: `DevDemoSeedersIntegrationTest` (`2/2`), `TenancyEndToEndIntegrationTests` (`5/5`), `CatalogAndStorefrontSearchIntegrationTest` passed locally, and GitHub Actions Run `50465153162` ran the full backend Spotless, Checkstyle, Spring Modulith, Testcontainers PostgreSQL suite, OpenAPI drift, frontend build/test, actionlint/gitleaks hygiene, and Trivy/CycloneDX container SBOM security gates (`5/5` jobs passed).

## 12. Security, Dependency Audit & Accessibility/Responsive Summary

- **Dependencies Added in Phase 8B:** `parse5@8.1.1` (MIT, WHATWG HTML parser for `rich-text.ts`) and dev/test dependency review under `pnpm-lock.yaml`; `pnpm audit --audit-level=high` clean (`0` high/critical), CI Trivy + CycloneDX SBOM checks passed (`50465153162`).
- **CSP & Proxy Boundaries:** No production `unsafe-inline` or `unsafe-eval`; default-deny BFF routes preserved (`docs`/internal/merchant/platform blocked); HMAC host resolution enforced; shopper credentials remain `HttpOnly` `Path=/` server-only.
- **Responsive & Accessibility Baseline:** Semantic landmarks (`banner`, `main`, `navigation`, `contentinfo`), skip-to-content link, downgraded nested rich-text `h1`->`h2`, keyboard-accessible mobile drawer (`Escape` + focus return), overflow-wrapped tables, descriptive alt text, and `0px` horizontal overflow across `320px`, `360px`, `390px`, `768px`, `1024px`, and `1440px`. Note: full WCAG 2.2 AA audit remains scoped to Phase `8G`.

## 13. Database & Backup Preservation Evidence

- **Zero Schema Migrations Added:** PostgreSQL stays cleanly at **Flyway `V061` (`61` successful migrations)** with **`80` `FORCE ROW LEVEL SECURITY` tables** verified read-only via `psql` against `commerceos-postgres`.
- **Persisted Demo Counts (`commerceos-postgres`):** `kitroom` (`3` collections, `6` products, `6` variants, `5` MinIO images, `7` pages) and `loomcraft` (`2` collections, `5` products, `5` variants, `4` MinIO images, `7` pages).
- **Backup Files Preserved Untouched (`C:\Projects\commerceos-backups\`):**
  - `commerceos-pre-7d6-v055-20261216.sql` (`1,001,642` bytes, `16-12-2026 15:15:42`)
  - `commerceos-pre-7e6-v059-20261217.sql` (`537,525` bytes, `17-12-2026 20:17:41`)

## 14. Git & CI Traceability (`8B.1`–`8B.6`)

| Checkpoint | Commit SHA | CI Run ID | Outcome |
|---|---|---|---|
| `8B.1` | `6e46ab7`, `9e38b84` | `50301442897` | `5/5` Passed |
| `8B.2` | `4c9fe27` | `50306479624` | `5/5` Passed |
| `8B.3` | `b036746` | `50316158669` | `5/5` Passed |
| `8B.4` | `be2304f` | `50457333520` | `5/5` Passed |
| `8B.5` | `f191076` | `50465153162` | `5/5` Passed |
| `8B.6` | Pending Push | Pending Push | Closure docs pending commit & CI |

## 15. Known Limitations & Performance Notes

- **Next.js `htmlLimitedBots: /.*/` Tradeoff (Deferred to `8G`):** Blocking streaming HTML metadata ensures `generateMetadata()` + `notFound()` reliably returns genuine HTTP `404` status codes instead of Next.js 16 soft-`200` shells on dynamic routes (`/collections/[slug]`, `/pages/[slug]`), at the cost of holding initial response flush until metadata resolves; revisit selective route pre-validation vs streaming TTFP optimization in Phase `8G`.
- **Policy HTML Format & Rich Text:** Current merchant policies use server-stored text/Markdown sanitized via `parse5`; full WYSIWYG merchant policy authoring belongs to `9C`/merchant workspace phases.
- **No Comprehensive WCAG 2.2 AA / Lighthouse Closure Yet:** Basic responsive layout, semantic headings, landmarks, and keyboard checks are verified; comprehensive automated axe-core, contrast matrix across custom merchant themes, Core Web Vitals, and SEO structured data closure belong to Phase `8G`.

## 16. Deferred External / Operational Gates (Preserved Open)

- `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`
- `REAL_SHIPROCKET_VERIFICATION_PENDING`
- `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`
- `MAIN_PROTECTED=False` (`RULES_COUNT=0` GitHub branch protection pending owner setup)
- Open Risks preserved: `R-02` (merchant discovery/pricing), `R-03` (Razorpay partner/e-mandate), `R-04` (Shiprocket rate limits/COD), `R-05` (India CA/GST & DPDP statutory review), `R-07` (production cloud/S3/email vendor).

## 17. Phase 8C Readiness Assessment

Phase `8B` provides a clean, CI-verified foundation for **Phase 8C — Product Search, Filtering, Pagination & `/products` Index**:
- Existing BFF routes, HMAC host signing, `no-store` caching, and `normalizeContentSlug` / error normalization are ready for `/api/v1/storefront/products` filtering and search parameters (`q`, `category`, `sort`, cursor).
- Reusable `ProductCard`, `ProductGrid`, `StorefrontCatalogSkeleton`, `StorefrontEmptyCatalogState`, `/storefront-theme.css` CSP delivery, and `MediaFrame` MinIO pipeline require zero structural rewrites for Phase `8C`.

## 18. Next Step Authorization

Phase `8B` closes upon pushing `.ai/PHASE_8B_REPORT.md` and `.ai/CURRENT_STATE.md` and confirming `5/5` remote GitHub Actions CI jobs succeed. **Stop here before Phase `8C`.**
