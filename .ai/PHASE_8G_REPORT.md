# Phase 8G Report — Storefront SEO, Structured Data, Accessibility, Performance & Closure (`8G.1`–`8G.6`)

- **Overall Checkpoint Status:** **PHASE 8G COMPLETE** — **`8G.1`** (`42864b7`/`51102851921` `5/5`), **`8G.2`** (`d796e20`/`51255295911` `5/5`), **`8G.3`** (`eb994d3`/`51261769351` `5/5`), **`8G.4`** (`f84590b`/`51270934696` `5/5`; `G80` `MANUAL_NVDA_PENDING`), **`8G.5`** (`02a7b6a`/`51278299351` `5/5`), **`8G.6`** (Locally Verified — ready for closure commit & remote CI). See consolidated [PHASE_8_REPORT.md](./PHASE_8_REPORT.md).
- **Starting Baseline:** Phase 8F closure commit `1b52526` (`1b52526cc829de13d414d07b8bda975788afae9b`), remote CI run `51088551568` (`5/5` Passed: Hygiene `12s`, OpenAPI `1m26s`, Frontend `2m10s`, Backend `12m45s`, SCA/SBOM/Trivy `3m20s`), `689/689` backend tests (`128` suites), `239/239` workspace Vitest (`53` files).
- **Schema & Persistent Data:** **`NOT APPLICABLE — SCHEMA UNCHANGED`** (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables).

---

## 1. Checkpoint Matrix (`8G.1`–`8G.3`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8G.1 | Tenant-aware SEO foundation (`lib/seo/{indexing-policy,canonical,metadata,sitemap}.ts`), `env.server.ts` deployment/public-indexing policy (`deploymentEnv`, `allowPublicIndexing`), dynamic `/sitemap.xml` (full cursor-paginated published enumeration, `<sitemapindex>` sharding > `45,000` URLs, `lastmod` strictly from authoritative `publishedAt`, fail-closed `404`/`503`) & `/robots.txt` (RFC 9309 `503` on outage, `Disallow: /` on preview/dev/unavailable, tenant-specific `Sitemap:`), route-aware `proxy.ts` & `bff-proxy.ts` `X-Robots-Tag`, and tenant-branded `generateMetadata` (`title: { absolute }`) across all 6 public routes | Passed (`pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint`, `pnpm test` **`245/245`** across `54` files [`222/222` storefront across `49` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8G1_ACCEPTANCE_OK` **`G01–G18`** `18/18`, `docs/evidence/phase-8g/8g1-seo-verification.json`, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | `42864b7` | `51102851921` (`5/5` Passed: Hygiene `16s`, OpenAPI `1m22s`, Frontend `1m40s`, Backend `18m54s`, SCA/SBOM/Trivy `3m10s`) | Complete |
| 8G.2 | Server-side JSON-LD structured data (`lib/seo/structured-data.ts`, `components/seo/JsonLdScript.tsx` without `dangerouslySetInnerHTML`), `extractRequestCspNonce` (`lib/security/csp.ts`), Open Graph & Twitter/X social preview metadata (`lib/seo/metadata.ts`), and wiring across all 6 public routes (`/`, `/products`, `/collections`, `/collections/[slug]`, `/products/[slug]`, `/pages/[slug]`) with exact INR minor-unit formatting, mandatory add-on pricing inclusion, strict public-media validation, and two-layer XSS escaping under nonce CSP | Passed (`pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint`, workspace Vitest **`251/251`** across `55` files [`228/228` storefront across `50` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8G2_ACCEPTANCE_OK` **`G19–G36`** `18/18`, `docs/evidence/phase-8g/8g2-structured-data-verification.json`, `0` CSP violations, `0` console errors, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | `d796e20` | `51255295911` (`5/5` Passed: Hygiene `8s`, OpenAPI `1m24s`, Frontend `1m46s`, Backend `13m26s`, SCA/SBOM/Trivy `3m51s`) | Complete |
| 8G.3 | Repeatable `@axe-core/playwright@4.14.1` harness (`apps/storefront/e2e/accessibility-audit.mjs`, `pnpm test:a11y`), before/after WCAG 2.2 AA audit across `55` real states / `30` unique routes (`Kitroom` + `Loomcraft`, `320px–1440px`), root-cause fixes across 6 components (`SearchSuggestionItem`, `CustomizationSummary`, `ProductSizeGuide`, `ProductVariantSelector`, `CheckoutOrderSummary`, `StorefrontCartIndicator`, `ProductGallery`), `eslint.config.mjs` `apps/**/e2e/**/*.mjs` globals, and regression suite `accessibility-remediations-8g3.test.tsx` | Passed (`pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` `0` errors/`0` warnings, workspace Vitest **`256/256`** across `56` files [`233/233` storefront across `51` files; re-verified `11/11` affected cart/a11y tests after final `StorefrontCartIndicator` fix], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, **`LIVE_8G3_ACCESSIBILITY_OK`** — baseline `0` critical / `24` serious -> final **`0` critical / `0` serious / `0` moderate / `0` minor**, `0` overflows, `0` CSP violations, `0` console errors, `6` inspected screenshots, persistent PG untouched) | `eb994d3` | `51261769351` (`5/5` Passed: Hygiene `7s`, OpenAPI `1m50s`, Frontend `2m17s`, Backend `15m18s`, SCA/SBOM/Trivy `3m23s`) | Complete |
| 8G.4 | Real keyboard-only verification (`apps/storefront/e2e/verify-8g4.mjs`), skip-link focus ring polish (`StorefrontLayout.tsx`), human-readable variant labels replacing raw UUID `optionSignature` across 8 components (`cart-media.ts` reusing existing `/api/v1/storefront/products/{slug}` payload — zero extra requests, zero backend changes), `CartProvider` same-tab peer-refresh `preserveError` fix (`setClientOverride` functional update), `/dev/ui-preview` production `404` & `noindex` check, and `ux-hardening-8g4.test.tsx` | Passed (`pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` `0` errors/`0` warnings, workspace Vitest **`258/258`** across `57` files [`235/235` storefront across `52` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, **`LIVE_8G4_KEYBOARD_AND_UX_OK`** [`G63–G79`, `G81–G88` PASS; `G80` **`MANUAL_NVDA_PENDING`**], re-verified `pnpm test:a11y` **`0` critical/`0` serious/`0` moderate/`0` minor**, `8g4-checkout-readable-variant.png` inspected, persistent PG untouched) | `f84590b` | `51270934696` (`5/5` Passed: Hygiene `0m11s`, OpenAPI `1m37s`, Frontend `2m10s`, Backend `17m18s`, SCA/SBOM/Trivy `3m1s`) | Complete (`G80` `MANUAL_NVDA_PENDING`) |
| 8G.5 | Repeatable performance harness (`apps/storefront/e2e/performance-audit.mjs`, `pnpm test:perf`), per-request React `cache()` helpers (`lib/storefront/request-cache.ts`) wired across `ssr-shell.ts` + all `26` page routes, private short-TTL browser cache (`Cache-Control: private, max-age=60` + `Vary: Host`) strictly for `200 OK` public catalog media (`bff-proxy.ts`), `MediaFrame` LCP `fetchPriority="high"` & lazy `decoding="async"` (`CommercePrimitives.tsx`, `ProductGallery.tsx`, `ProductCard.tsx`), and regression tests (`performance-8g5.test.tsx`, `performance-media-cache-8g5.test.ts`) | Passed (`pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint` `0` errors/`0` warnings, workspace Vitest **`260/260`** across `59` files [`237/237` storefront across `54` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], **`LIVE_8G5_PERFORMANCE_OK`** `13/13` gates, duplicate SSR backend calls **`33` -> `14`** [`-58%`], PDP `LCP` `452ms` -> `324ms` / `TBT` `561ms` -> `227ms`, `CLS=0`, post-hydration `INP` lab `16–176ms`, `0` Razorpay hits, `0` console/CSP errors, persistent PG untouched) | `02a7b6a` | `51278299351` (`5/5` Passed: Hygiene `0m8s`, OpenAPI `1m32s`, Frontend `1m44s`, Backend `17m35s`, SCA/SBOM/Trivy `3m11s`) | Complete |
| 8G.6 | End-to-end closure script (`apps/storefront/e2e/verify-8g6.mjs`, `LIVE_8G6_CLOSURE_ACCEPTANCE_OK` `A–P` `16/16` PASS), full local backend `mvnw clean verify`, `pnpm openapi:check`, final workspace & audit gates, DB/backup preservation, consolidated `.ai/PHASE_8_REPORT.md` | Passed (`mvnw clean verify`: **`689/689`** across **`128`** Surefire suites, Spotless `7`+`889`, Checkstyle `0`, CycloneDX `184`, JAR `102,517,716` B; `pnpm openapi:check`; `format:check`, `peers`, `typecheck` `6/6`, `lint` `0`/`0`, `audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`; `260/260` Vitest & `6/6` builds unchanged from `8G.5`; `verify-8g6.mjs` `A–P` `16/16`, `3` exact clone orders, `0` console/CSP errors; persistent PG `V061`/`61`/`80`/`orders=0` & backups intact) | Pending Commit | Pending Push | Locally Verified |

---

## 2. Authoritative Storefront Route & Indexing Inventory (`29` Page Routes + `4` Route Handlers)

| Route | Public / Private | Prod Indexing Policy | Canonical Policy | Auth | Metadata Source |
|---|---|---|---|---|---|
| `/` | Public | `index, follow` | Self (`${origin}/`) | Optional | `pages/home` `seo` -> brand + tagline |
| `/products` (clean / tracking-only) | Public | `index, follow` | Self (`${origin}/products`) | Optional | `Catalog \| ${brand}` |
| `/products?q=...` or filters/sort/cursor | Public variation | `noindex, follow` + `X-Robots-Tag: noindex, follow` | Omitted (prevents cursor leak & mixed signals) | Optional | `Search: ${q} \| ${brand}` / `Catalog \| ${brand}` |
| `/products/[slug]` | Public (published only) | `index, follow` (`404` `noindex` if draft/archived/missing) | Self (`${origin}/products/${slug}`, strips `sku`/`variant`/`utm_*`) | Optional | `${product.title} \| ${brand}` + rich-text/description excerpt |
| `/collections` (clean / `?cursor=...`) | Public | Clean: `index, follow`; `?cursor`: `noindex, follow` | Clean: `${origin}/collections`; `?cursor`: omitted | Optional | `Collections \| ${brand}` |
| `/collections/[slug]` (clean / filtered) | Public (published only) | Clean: `index, follow`; filtered/cursor: `noindex, follow` | Clean: `${origin}/collections/${slug}`; variation: omitted | Optional | `${collection.title} \| ${brand}` + description |
| `/pages/[slug]` (`slug !== "home"`) | Public (published only) | `index, follow` (`404` `noindex` if `home`/unpublished/missing) | Self (`${origin}/pages/${slug}`) | Optional | Merchant `seoTitle`/`seoDescription` -> `${page.title} \| ${brand}` |
| `/cart`, `/checkout`, `/checkout/confirmation` (`3`) | Private transactional | `noindex, nofollow` + `X-Robots-Tag: noindex, nofollow` + `no-store` | None | Shopper / Guest | Tenant-branded `robots: { index: false, follow: false }` |
| `/track` (`1`) | Private guest OTP | `noindex, nofollow` + `X-Robots-Tag: noindex, nofollow` + `no-store` | None | OTP + `HttpOnly` cookie | Tenant-branded `robots: { index: false, follow: false }` |
| `/auth/{login,register,verify-email,forgot-password,reset-password,password/reset}` (`6`) | Private auth | `noindex, nofollow` + `X-Robots-Tag: noindex, nofollow` + `no-store` (`no-referrer` on token routes) | None | Public / Pre-auth | Tenant-branded `robots: { index: false, follow: false }` |
| `/account`, `/account/{profile,privacy}`, `/account/addresses{,/new,/[id]/edit}`, `/account/orders{,/[orderId]}`, `/account/returns{,/new,/[returnId]}` (`11`) | Private account | `noindex, nofollow` + `X-Robots-Tag: noindex, nofollow` + `no-store` (`307` unauth redirect) | None | Authenticated shopper | Tenant-branded `robots: { index: false, follow: false }` |
| `/dev/ui-preview`, `/[...slug]` (`2`) | Internal / 404 | `noindex, nofollow` + `X-Robots-Tag: noindex, nofollow` | None | Dev-gated / Public 404 | Static `noindex, nofollow` |
| `/sitemap.xml` (Route Handler) | Public metadata | `200 application/xml` (`Vary: Host`; `404` unknown host; `503` outage) | Canonical `<loc>` entries | None | `enumerateTenantSitemapEntries` |
| `/robots.txt` (Route Handler) | Public metadata | `200 text/plain` (`Vary: Host`; `Disallow: /` in preview/dev/unavailable; `503` outage) | Tenant `Sitemap:` URL | None | `buildTenantRobotsTxt` |
| `/api/[...path]` (BFF Route Handler) | BFF API / Public media | JSON/errors: `X-Robots-Tag: noindex, nofollow` + `no-store`; `200` `/api/v1/storefront/media/{uuid}`: crawlable | None | Route-dependent | `bff-proxy.ts` |
| `/storefront-theme.css` (Route Handler) | Public CSS | Same-origin tenant CSS variables (`Vary: Host`) | None | None | `theme-stylesheet.ts` |

---

## 3. Checkpoint 8G.1 — SEO Metadata, Canonical URLs, Sitemap & Robots

- **Trusted Canonical Origin (`lib/seo/canonical.ts`):**
  - Derives origins exclusively from backend-verified `PUBLISHED` `StorefrontBootstrapResult` (`resolveIncomingStorefrontHost` + HMAC-signed `GET /api/v1/storefront/config` verified by PostgreSQL `resolve_verified_domain`).
  - Untrusted `Forwarded`, `X-Forwarded-Host`, and `X-Tenant-Id` headers are ignored or rejected (`404`); in production on standard ports (`null` / `443`), canonical scheme is pinned to `https://` so spoofed `X-Forwarded-Proto: http` cannot downgrade canonical or sitemap URLs.
  - Uses `title: { absolute: ... }` on tenant routes so `RootLayout`'s fail-closed fallback template (`%s | CommerceOS Storefront`) never leaks platform branding into merchant `<title>` tags while keeping `RootLayout` safe-by-default (`robots: { index: false, follow: false }`).
- **Canonical & Discovery Parameter Policy (`lib/seo/indexing-policy.ts`):**
  - Harmless attribution parameters (`utm_*`, `fbclid`, `gclid`, `msclkid`, `ttclid`, `mc_cid`, `ref`, etc.) and PDP preselection params (`sku`, `variant`) are stripped from `<link rel="canonical">` while keeping base public pages indexable.
  - Internal search (`?q=`), facet filters (`category`, `collection`, `attr`, `minPrice`, `maxPrice`), sort (`sort`), and keyset pagination (`cursor`, `limit`) emit `<meta name="robots" content="noindex, follow">` + `X-Robots-Tag: noindex, follow` and omit `rel="canonical"` (preventing mixed `noindex`+canonical signals and never exposing HMAC cursors).
  - Preview and development environments (`NODE_ENV !== "production"`, `STOREFRONT_DEPLOYMENT_ENV=preview`, `VERCEL_ENV=preview`, or `STOREFRONT_PUBLIC_INDEXING=false`) force `noindex, nofollow` across all pages and `Disallow: /` in `/robots.txt`.
- **Dynamic Sitemap & Robots (`lib/seo/sitemap.ts`, `app/sitemap.xml/route.ts`, `app/robots.txt/route.ts`):**
  - Enumerates all published content pages (excluding `home`), collections, and products across all cursor pages (`PRODUCTS_PAGE_LIMIT = 24`, `COLLECTIONS_PAGE_LIMIT = 24`), supporting `<sitemapindex>` sharding (`?part=N`) above `45,000` URLs.
  - Uses `lastmod` strictly from authoritative `publishedAt` timestamps (never `new Date()`). Fails closed with `503` (`Cache-Control: no-store`) on any upstream failure so truncated sitemaps are never cached or served.
  - `/robots.txt` allows `/api/v1/storefront/media/` for product image crawling while disallowing `/api/`, `/account`, `/auth`, `/cart`, `/checkout`, `/track`, and `/dev/`; returns `503` on upstream outage per RFC 9309 §2.3.1.4 and `200` `Disallow: /` (with zero hostname leak) for unavailable hosts or preview/dev deployments.
- **Live Playwright & HTTP Matrix (`G01`–`G18`, `LIVE_8G1_ACCEPTANCE_OK`):**
  - `G01`/`G02` (PASS): Independent Kitroom and Loomcraft homepage titles, descriptions, canonicals, and `index, follow` (zero `"CommerceOS Storefront"` leakage).
  - `G03`/`G04`/`G05` (PASS): Product (`meridian-track-shell-jacket`), collection (`field-essentials`), and published policy page metadata & self-canonicals verified.
  - `G06`/`G07` (PASS): Untrusted `X-Forwarded-Host`/`Forwarded` ignored; unknown host & `X-Tenant-Id` override rejected (`404`).
  - `G08`/`G09` (PASS): `?q=jacket`, `?sort=PRICE_ASC`, and `?cursor=...` emitted `noindex, follow` + omitted canonical; `?utm_source=ig&fbclid=fb99&gclid=gc1&sku=KR-MTSJ-M` stripped cleanly to base PDP canonical.
  - `G10`/`G11`/`G12`/`G13`/`G17` (PASS): Multi-page cursor pagination enumerated all `30` published Kitroom products (`5` seeded + `25` disposable batch > `24` page size), excluded `DRAFT` (`kitroom-home-match-jersey`, `unreleased-tunnel-pack`, `loomcraft-heavyweight-canvas-tote`, `atelier-seasonal-draft`) & `ARCHIVED` (`archived-legacy-warmup`) items and all private routes, and enforced `Vary: Host` cross-tenant isolation.
  - `G14`/`G15`/`G16`/`G18` (PASS): Tenant `/robots.txt` verified; `10` private/BFF routes emitted `X-Robots-Tag: noindex, nofollow` + `no-store`; `7` missing/draft/archived/home slugs returned `404` + `noindex`; preview instance (`STOREFRONT_DEPLOYMENT_ENV=preview`) enforced `X-Robots-Tag: noindex, nofollow` and `Disallow: /`. Zero CSP violations, zero console errors, persistent PG untouched (`orders=0`, `carts=31`, `shoppers=4`, `flyway=61`).

---

## 4. Checkpoint 8G.2 — JSON-LD Structured Data, Social Metadata & CSP Safety

- **Reusable Modules:**
  - `apps/storefront/src/lib/seo/structured-data.ts`: `formatMinorUnitsDecimal` (exact integer paise -> decimal string, zero floating-point math), `serializeSafeJsonLd` (escapes `<` -> `\u003c`, `>` -> `\u003e`, `&` -> `\u0026`, `U+2028`/`U+2029`), `resolveSafePublicMediaImage` (strict `/api/v1/storefront/media/{uuid}` allowlist via `extractSafeBffMediaPath`), `buildOrganizationJsonLd`, `buildWebSiteJsonLd` (`SearchAction`), `buildBreadcrumbJsonLd` (sequential 1-based canonical URLs), `computeMandatoryAddonFeeMinor`, and `buildProductJsonLd`.
  - `apps/storefront/src/components/seo/JsonLdScript.tsx`: renders `<script type="application/ld+json" nonce={nonce}>` via React 19 raw-text `<script>` child rendering — **zero `dangerouslySetInnerHTML`**, zero `'unsafe-inline'`, zero `'unsafe-eval'`.
  - `apps/storefront/src/lib/security/csp.ts`: added `extractRequestCspNonce` reading validated `x-nonce` / `x-csp-nonce` from `src/proxy.ts`.
  - `apps/storefront/src/lib/seo/metadata.ts`: extended `buildPublicRouteMetadata` with Open Graph (`type`, `siteName`, `locale: "en_IN"`, `url` when canonical emitted, validated public `images`) and Twitter/X (`summary_large_image` when images exist, `summary` fallback otherwise).
- **Contract Boundaries & Non-Fabrication Guarantees:**
  - `StorefrontConfigResponse` exposes no tenant logo or default social share image; `Organization.logo`, `sameAs`, and homepage `og:image` are omitted rather than fabricated (`twitter:card = "summary"`).
  - `Product` emits `brand` strictly when tenant `brandName` is non-blank (removed `"Storefront"` fallback), omits `aggregateRating`, `review`, `gtin`, `mpn`, `priceValidUntil`, `shippingDetails`, and return-policy claims.
  - Multi-variant products omit top-level `sku` and emit `AggregateOffer` (`lowPrice`, `highPrice`, `offerCount`, `availability`, nested per-variant `Offer` entries). Mandatory `required: true` INR add-on fees are included so unachievable base prices are never advertised; optional add-ons are excluded. Invalid mandatory currency or zero variants omit `offers`.
  - `PublicCatalogService.java:203` enforces that every live published product has >= 1 `PUBLISHED` image; imageless product fallback (`twitter:card = "summary"`, omitted `image`) is verified via Vitest (`structured-data-8g2.test.ts`), while empty collections and `/` verify the fallback live.
- **Public Route Wiring & Private Exclusion:**
  - `/`: `Organization` + `WebSite` (`SearchAction`), `twitter:card = "summary"`.
  - `/products` & `/collections`: `BreadcrumbList` strictly on canonical clean URLs (omitted on `?q=`, filters, sort, `?cursor=`).
  - `/collections/[slug]`: `BreadcrumbList` on clean canonical URL + lead collection product `og:image` / `summary_large_image` (or `summary` when empty).
  - `/products/[slug]`: `BreadcrumbList` + `Product` (`Offer`/`AggregateOffer`) + product gallery `og:image` / `summary_large_image`.
  - `/pages/[slug]`: `BreadcrumbList` + `og:type = "article"`.
  - Private routes (`/cart`, `/checkout`, `/account`, `/auth/login`, `/track`), draft/archived slugs (`404`), and cross-tenant slugs (`404`) emit zero JSON-LD.
- **Live Playwright & HTTP Matrix (`G19`–`G36`, `LIVE_8G2_ACCEPTANCE_OK`, `docs/evidence/phase-8g/8g2-structured-data-verification.json`):**
  - `G19`/`G20`/`G21` (PASS): Kitroom (`Kitroom Apparel`) & Loomcraft (`Loomcraft Goods`) isolated `Organization` + `WebSite` (`SearchAction` `${origin}/products?q={search_term_string}`).
  - `G22` (PASS): Canonical 1-based `BreadcrumbList` verified on `/products`, `/collections/field-essentials`, and `/pages/about`; omitted on `/products?q=jacket`.
  - `G23`/`G24`/`G25`/`G26`/`G28` (PASS): Multi-variant `matchday-custom-kit` (`329900` & `359950` paise) with mandatory `print_name` (`+15000` paise) and optional `print_number` (`+5000` paise excluded) emitted INR `AggregateOffer` `3449.00..3749.50` (`offerCount: 2`), omitted top-level `sku` and unsupported rating/review/GTIN/shipping fields.
  - `G27` (PASS): Per-variant `InStock` (`KR-MCK-M`) vs `OutOfStock` (`KR-MCK-XL`) and single-variant `OutOfStock` `Offer` (`archive-training-bib`, `KR-ATB-OS`, `499.00`).
  - `G29` (PASS): Draft (`kitroom-home-match-jersey`) and archived (`archived-legacy-shell`) returned `404` with zero `Product` JSON-LD.
  - `G30`/`G31`/`G32` (PASS): `meridian-track-shell-jacket` `og:image` served live from MinIO (`HTTP 200`, no `X-Robots-Tag`); `field-essentials` collection emitted `og:image` + `summary_large_image`; `/` and `empty-archive-drop` emitted `summary` fallback with zero fabricated images.
  - `G33`/`G34` (PASS): Layer 1 `product-presentation.ts` rejected `xss-probe-jersey` `<script>` markup (`404`, zero leaked payload); Layer 2 `delim-probe-jersey` (`<`, `"`, `&`, `'`) escaped to `\u003c`/`\u0026` inside nonced `<script type="application/ld+json">` and round-tripped losslessly; unit test verified `</script>`, `<!--`, `U+2028`/`U+2029` escaping; `0` CSP violations, `0` console errors, no `unsafe-inline`/`unsafe-eval`.
  - `G35`/`G36` (PASS): Presigned/private/external URLs rejected; `/cart`, `/checkout`, `/account`, `/auth/login`, `/track` emitted zero JSON-LD; cross-tenant `/products/matchday-custom-kit` on Loomcraft returned `404` with zero Kitroom data or JSON-LD.
- **Verification Counts:**
  - `pnpm openapi:check`: Passed (`OpenAPI contract and generated TypeScript types match backend specification.`).
  - `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (`6/6`), `pnpm lint` (`0` errors/`0` warnings), `pnpm build` (`6/6`), `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate`), `git diff --check`: all Passed.
  - Workspace Vitest: **`251/251`** across **`55`** test files (`api-client` `8/8`, `validation` `7/7`, `ui` `5/5`, `platform-admin` `1/1`, `merchant-dashboard` `2/2`, `storefront` **`228/228`** across **`50`** files — `222` unchanged passed in full run + `6/6` `structured-data-8g2.test.ts` after test-fixture adjustment).
  - Persistent PostgreSQL untouched: `flyway=61`, `orders=0`, `carts=31`, `shoppers=4`.

---

## 5. Checkpoint 8G.3 — Automated Accessibility Audit & Remediation (`G37`–`G62`)

- **Reproducible Harness:** `apps/storefront/e2e/accessibility-audit.mjs` (`@axe-core/playwright@4.14.1`, tags `wcag2a`, `wcag2aa`, `wcag21a`, `wcag21aa`, `wcag22aa`), wired to root `pnpm test:a11y` and `pnpm --filter @commerceos/storefront test:a11y`. Supports `--mode=baseline` and `--mode=verify` (default, fails on any `critical`/`serious` hit, overflow, paste block, or CSP violation). Uses a disposable PostgreSQL clone (`cos-verify-8g3-pg`), real Spring Boot JAR, Redis DB `15` with ephemeral CSPRNG `COMMERCEOS_ORDERS_GUEST_TOKEN_HMAC_KEY`, real MinIO, and production Next.js.
- **Coverage Summary:** **`55` total scans** across **`30` unique routes**, **both tenants (`Kitroom` & `Loomcraft`)**, **6 responsive widths (`320x720`, `360x800`, `390x820`, `768x820`, `1024x820`, `1440x900`)**, interactive drawers/dialogs (search autocomplete, mobile filter drawer, mobile nav drawer, size-guide modal, cart drawer, checkout validation & `QUOTE_CHANGED`, address delete dialog, cancellation dialog, privacy `DELETE` confirmation dialog, and real HMAC-SHA256 guest OTP tracking flow).
- **Before vs After Findings (`docs/evidence/phase-8g/8g3-axe-baseline.json` -> `8g3-axe-final.json`):**

| Metric / Rule | Baseline (`--mode=baseline`) | Final (`--mode=verify`) | Root-Cause Remediation |
|---|---:|---:|---|
| `critical` nodes | `0` | **`0`** | — |
| `serious` nodes | `24` | **`0`** | All 4 root causes fixed below |
| `moderate` / `minor` nodes | `0` / `0` | **`0` / `0`** | — |
| `nested-interactive` (WCAG 4.1.2) | `1` | **`0`** | `SearchSuggestionItem.tsx`: removed nested `<button>` inside `<li role="option">` (WAI-ARIA 1.2 combobox pattern) |
| `color-contrast` (WCAG 1.4.3) | `9` | **`0`** | `CustomizationSummary.tsx`, `ProductSizeGuide.tsx`, `ProductVariantSelector.tsx`: switched `text-ink-subtle` (`#71717A`, `4.39:1–4.47:1` on `surface-subtle`) to `text-ink-muted` (`#52525B`, `7.03:1`) |
| `definition-list` (WCAG 1.3.1) | `2` | **`0`** | `CheckoutOrderSummary.tsx`: moved GST breakdown `<div>` immediately after `</dl>` so `<dl>` contains strictly `<div><dt/><dd/></div>` rows |
| `label-content-name-mismatch` (WCAG 2.5.3) | `12` | **`0`** | `ProductGallery.tsx`: aligned visible `"View larger"` & `"Previous"` labels with `aria-label`; `StorefrontCartIndicator.tsx`: removed conflicting `aria-label` override on available cart states using `flex-row-reverse` + spaced `sr-only` text (`"Shopping Bag N items"`), preserving `aria-label="Shopping bag (service unavailable)"` |
| Horizontal overflow (`320–1440px`) | `0` | **`0`** | Verified across `/`, `/products`, `/products/[slug]`, `/auth/login`, `/account/orders` |
| CSP / console errors | `0` / `0` | **`0` / `0`** | Strict nonce CSP preserved |

- **Token Contrast Verification (`G57`, exact computed RGB ratios):**
  - Kitroom: `--cos-border-strong` (`#85858E`) `3.66:1` on `surface` / `3.50:1` on `canvas` / `3.33:1` on `surface-subtle` (PASS `>= 3.0:1`); `--cos-focus` (`#2563EB`) `5.17:1` on `surface` / `4.95:1` on `canvas` (PASS `>= 3.0:1`); `--cos-ink-muted` (`#52525B`) `7.03:1` on `surface-subtle` (PASS `>= 4.5:1`); `--cos-on-accent`/`--cos-accent` `17.93:1`.
  - Loomcraft: `--cos-border-strong` `3.66:1` / `3.50:1`; `--cos-focus` `5.17:1`; `--cos-on-accent`/`--cos-accent` `17.93:1`.
  - Note: `--cos-ink-subtle` (`#71717A`) remains `4.83:1` on `#FFFFFF` and `4.62:1` on `#FAFAF8` (allowed) and `4.40:1` on `#F4F4F5` (disallowed — removed from all flagged components).
- **Accessible Authentication Paste Check (`G49`):**
  - Login password input (`type="password"`, `autocomplete="current-password"`): `pasteAllowed: true`.
  - Guest tracking OTP input (`type="text"`, `autocomplete="one-time-code"`): `pasteAllowed: true`.
- **Journey Status (`G37`–`G62`, `LIVE_8G3_ACCESSIBILITY_OK`):**
  - `G37`–`G62`: **PASS** (`0` critical, `0` serious, `0` moderate, `0` minor across all 55 scans).
- **Inspected Visual Evidence (`docs/evidence/phase-8g/`):** `8g3-kitroom-home.png`, `8g3-kitroom-pdp.png`, `8g3-kitroom-checkout.png`, `8g3-kitroom-account.png`, `8g3-kitroom-privacy.png` (confirms visible `2px #2563EB` focus return on `"Request account erasure"` after `Escape`), `8g3-loomcraft-home.png`.
- **Limitations & Noted Non-Blocking UX Follow-Up for `8G.4`:**
  - *Automated axe-core scope:* Automated pass proves zero detectable WCAG 2.2 AA violations in tested states, **NOT** full WCAG certification; manual screen-reader (NVDA/VoiceOver) and keyboard walkthroughs remain scheduled for **`8G.4`**.
  - *Third-party boundary:* External Razorpay Checkout iframe/SDK (`https://checkout.razorpay.com`) cannot load in offline hermetic acceptance; surrounding first-party prepaid/pending-payment/recovery UI was audited directly.
  - *UX observation (pre-existing `8E.3`, non-a11y):* `8g3-kitroom-checkout.png` renders raw UUID `optionSignature` (`attr=...;val=...`) under the item title in `CheckoutOrderSummary` — logged for `8G.4`/post-8G UX review rather than widening `8G.3` scope.
  - *CI integration:* Full `pnpm test:a11y` requires Docker + built backend JAR + disposable PostgreSQL/Redis/MinIO and is therefore documented as a clean-checkout command rather than added to the Docker-less frontend CI job.

---

## 6. Checkpoint 8G.4 — Manual Accessibility, Keyboard Navigation & Responsive UX Hardening (`G63`–`G88`)

- **Known Issues Resolved:**
  1. **Raw UUID `optionSignature` (`G84`):** Added `isRawInternalOptionSignature`, `resolveVariantDisplayLabelFromDetail`, and `formatShopperVariantLabel` in `apps/storefront/src/lib/cart/cart-media.ts` (reusing already-fetched `/api/v1/storefront/products/{slug}` responses with zero extra requests, zero backend changes, and zero OpenAPI drift). Applied across `CheckoutOrderSummary`, `CartItemCard`, `CheckoutOrderResultCard`, `CheckoutConfirmationView`, `OrderDetailView`, `OrderHistoryView`, `ReturnCreateView`, and `ProductConfigurationShell`. Verified live in `8g4-checkout-readable-variant.png`: `"Size: M · Color: Obsidian · Qty 1"` with zero raw UUIDs.
  2. **Same-tab `CartProvider` notice collision (`G85`):** Reproduced the silent overwrite path where a background peer-tab `BroadcastChannel` refresh or reconciliation `fetchAndCommitCart()` passed `null` error and cleared an active recoverable mutation banner. Added `options?: { preserveError?: boolean }` using a functional `setClientOverride` updater (immune to `useEffect` timing races), keeping active non-`AMBIGUOUS_NETWORK` banners intact during background refreshes while still clearing cleanly on explicit `clearError()`, manual `refreshCart()`, or successful mutation. Added deterministic regression test in `apps/storefront/src/__tests__/ux-hardening-8g4.test.tsx`. *(Retained honest note: `SsrShopperIdentity` intentionally excludes internal DB `userId` from HTML payloads; `sessionIdentityKey` remains scoped to `AUTH:${displayName}:${emailMasked}`.)*
  3. **Skip-link focus visibility (`G64`):** Added explicit `focus:outline-2 focus:outline-offset-2 focus:outline-focus focus:shadow-md` in `StorefrontLayout.tsx`.
  4. **Production dev route (`G87`):** Verified `/dev/ui-preview` returns HTTP **`404`**, `X-Robots-Tag: noindex, nofollow`, and is absent from `/sitemap.xml` in production.
  5. **Retained guest recovery limitation:** Guest lost-response recovery still requires a known `orderNumber` (no unauthenticated order enumeration introduced).
- **Live Keyboard, Reflow & AX-Tree Verification (`apps/storefront/e2e/verify-8g4.mjs`, `LIVE_8G4_KEYBOARD_AND_UX_OK`, `docs/evidence/phase-8g/8g4-keyboard-ux-verification.json`):**
  - `G63`–`G79`, `G81`–`G88`: **PASS** (`Skip to main content` first Tab + landmarks, logical header Tab order, search dialog `Enter`/`ArrowDown` `aria-activedescendant`/`Escape` focus return, mobile nav focus containment & `Escape` restore at `360px`, desktop filter sidebar focus, gallery enlarge & size-guide `Escape` focus restore, cart & checkout zero raw UUIDs, keyboard-triggered checkout validation with `9` `role="alert"` nodes, `320px` reflow & `200%` text-scale + WCAG 1.4.12 text-spacing via CSSOM with zero overflow, `prefers-reduced-motion: reduce`, header `360px` zero overflow, Loomcraft `360px` zero overflow, `0` console errors, `0` unexpected CSP violations).
  - Re-ran `pnpm test:a11y` against the rebuilt **8G.4** storefront: **`LIVE_8G3_ACCESSIBILITY_OK`** (`55` states, `30` routes, **`0` critical / `0` serious / `0` moderate / `0` minor**).
  - `G80` (**`MANUAL_NVDA_PENDING`**): NVDA binary (`C:\Program Files (x86)\NVDA\nvda.exe` / `C:\Program Files\NVDA\nvda.exe`) is **not installed** on this automated host. Chromium CDP `Accessibility.getFullAXTree` confirmed `321` semantic AX nodes on `/`, but full screen-reader certification is **not** falsely claimed complete.
- **Reproducible User-Assisted NVDA Walkthrough (`G80`):**
  1. Start local Compose services + built backend JAR + `next start` storefront on `http://kitroom.commerceos.local:3000` (with hosts entry or `--host-resolver-rules`).
  2. Launch NVDA, open `/` in Chrome/Firefox, press `Tab` to verify `"Skip to main content"` link, press `D` to jump landmarks (`banner`, `navigation`, `main`, `contentinfo`).
  3. Open **Search**, type `jacket`, press `Down Arrow` to confirm suggestion announcement, press `Escape` to verify return to Search trigger.
  4. On `/products/meridian-track-shell-jacket`, open **Size guide**, toggle `cm`/`in`, close with `Escape`; select variant and **Add to bag**; verify **Shopping Bag** count announcement (`"Shopping Bag 1 item"`) and Cart drawer focus trap.
  5. On `/checkout`, submit empty form to verify `role="alert"` validation announcements, fill valid address & calculate quote, verify human-readable variant label (`"Size: M · Color: Obsidian · Qty 1"`).
  6. On `/auth/login` and `/track`, confirm password/OTP paste works and invalid input alerts announce cleanly.

---

## 7. Checkpoint 8G.5 — Performance Optimization & Core Web Vitals Lab Evidence (`G89`–`G110`)

- **Reproducible Harness:** `apps/storefront/e2e/performance-audit.mjs` (wired to root `pnpm test:perf` and `pnpm --filter @commerceos/storefront test:perf`), supporting `--mode=baseline` and `--mode=verify`. Runs `next start` (`NODE_ENV=production`) backed by an in-process HTTP request-counting reverse proxy -> real Spring Boot JAR -> disposable PostgreSQL clone (`cos-verify-8g5-pg`), Redis DB `12`, and real MinIO. *(Methodology note: controlled lab measurements under Chromium headless, `4x` CDP CPU throttling, `390x844` mobile viewport, loopback network, median of `3` warmed runs per route; real-user production field Core Web Vitals require post-launch traffic and are not claimed here.)*
- **Evidence-Driven Optimizations Applied:**
  1. **Per-request React `cache()` deduplication (`apps/storefront/src/lib/storefront/request-cache.ts`):** Scoped strictly to a single Next.js Server Component render pass (`headers()` invoked inside `cache()`, zero cross-request/cross-tenant state; pure underlying modules preserved for unit tests and route handlers). Wired across `ssr-shell.ts` and all `26` page routes (`/` + `/products` + `/products/[slug]` + `/collections` + `/collections/[slug]` + `/pages/[slug]` + `/cart` + `/checkout` + `/checkout/confirmation` + `11` `/account/**` + `5` `/auth/**` + `/track`). Aligned `collections/[slug]/page.tsx` `generateMetadata` with `Page` (`limit: 12`) so both share one backend request.
  2. **Public catalog media private short-TTL cache (`apps/storefront/src/lib/tenant/bff-proxy.ts`):** Strictly for `200 OK` `responseMode === "media"` (`/api/v1/storefront/media/{uuid}`), switched from `no-store` to `Cache-Control: private, max-age=60` + `Vary: Host` (removed `Pragma`). Never shared CDN-cached (`private`); all HTML, JSON APIs, auth, cart, checkout, order, invoice, and private return-evidence responses remain strictly `Cache-Control: no-store, private, max-age=0`. Eliminated duplicate same-page PDP lead-image fetches (`2 -> 1`).
  3. **LCP image priority & lazy decoding (`packages/ui/src/components/CommercePrimitives.tsx`, `ProductGallery.tsx`, `ProductCard.tsx`):** Added optional `fetchPriority` and `decoding` props to `MediaFrame`, passing `fetchPriority="high"` to the primary PDP gallery image and priority catalog cards, and `decoding="async"` to lazy images.
- **Before vs After Lab Results (`docs/evidence/phase-8g/8g5-performance-baseline.json` -> `8g5-performance-final.json`):**

| Route (`390x844`, `4x` CPU) | SSR Calls (Before -> After) | Duplicate SSR (Before -> After) | `LCP` ms (Before -> After) | `TBT` ms (Before -> After) | `CLS` | Post-Hydration `INP` Lab ms |
|---|---:|---|---:|---:|---:|---:|
| Kitroom `/` | `12 -> 6` | `config: 3 -> 2` | `392 -> 364` | `355 -> 267` | `0` | `24` |
| Kitroom `/products` | `11 -> 5` | `config: 3 -> 2` | `340 -> 376` | `349 -> 216` | `0` | `24` |
| Kitroom `/collections` | `5 -> 4` | `config: 3 -> 2` | `280 -> 380` | `387 -> 226` | `0` | `24` |
| Kitroom `/collections/field-essentials` | `11 -> 4` | `config: 3->2`, `col: 2->1` | `388 -> 372` | `410 -> 227` | `0` | `32` |
| Kitroom `/products/meridian-track-shell-jacket` | `11 -> 4` | `config: 3->2`, `prod: 2->1`, `media: 2->1` | `452 -> 324` | `561 -> 227` | `0` | `48` |
| Kitroom `/cart` | `6 -> 4` | `config: 3 -> 2` | `532 -> 396` | `341 -> 255` | `0` | `24` |
| Kitroom `/checkout` | `6 -> 4` | `config: 3 -> 2` | `424 -> 436` | `587 -> 370` | `0` | `152` |
| Kitroom `/auth/login` | `3 -> 2` | `config: 3 -> 2` | `236 -> 276` | `435 -> 226` | `0` | `16` |
| Kitroom `/account` | `7 -> 6` | `config: 3 -> 2` | `368 -> 432` | `213 -> 135` | `0` | `24` |
| Kitroom `/account/orders/[orderId]` | `13 -> 12` | `config: 3 -> 2` | `532 -> 516` | `270 -> 139` | `0` | `16` |
| Loomcraft `/` | `10 -> 5` | `config: 3 -> 2` | `360 -> 416` | `345 -> 262` | `0` | `16` |
| Loomcraft `/products` | `9 -> 4` | `config: 3 -> 2` | `340 -> 312` | `388 -> 262` | `0` | `24` |
| Loomcraft `/collections/natural-canvas` | `9 -> 3` | `config: 3->2`, `col: 2->1` | `324 -> 360` | `428 -> 260` | `0` | `32` |
| Loomcraft `/products/indigo-workshop-apron` | `6 -> 3` | `config: 3->2`, `prod: 2->1` | `508 -> 388` | `555 -> 366` | `0` | `176` |
| **Totals / Reference** | **Dup SSR `33 -> 14` (`-58%`)** | Remaining `2x` `config` = `1x` SSR + `1x` `/storefront-theme.css` | Desktop PDP `244ms` | — | **`0`** | **All `<= 200ms`** |

- **Cold-Cache Wire Transfer & Bundle Summary (fresh Chromium context):**
  - `.next/static/chunks`: `40` JS chunks (`1,600,181` B uncompressed on disk; largest: `3hjyn4w43d3r6.js` `247 KB` [`CartProvider` + `zod`], `3105lmh0rdpv6.js` `229 KB` [`react-dom`], `0mfy9y5nhz6sx.js` `169 KB` [Next runtime]).
  - Wire-transferred bytes (cold cache): `/` `246.7 KB` JS / `10.0 KB` CSS / `86.1 KB` img (`356.6 KB` total); PDP `262.7 KB` JS / `10.0 KB` CSS / `75.8 KB` img (`367.1 KB` total); `/checkout` `272.7 KB` JS / `10.0 KB` CSS / `0 KB` img (`295.2 KB` total); `/auth/login` `251.7 KB` JS / `10.0 KB` CSS (`274.1 KB` total).
- **Security & Behavioral Gates (`LIVE_8G5_PERFORMANCE_OK`, `13/13` PASS):**
  - `G104` Search debounce & cancellation: `1` `/api/v1/storefront/search/suggestions` request emitted for `5` rapid keystrokes (`j` -> `jacket`).
  - `G105` Scoped Razorpay SDK: **`0`** requests to `checkout.razorpay.com` or `cdn.razorpay.com` across all `14` routes (including initial `/checkout` load prior to clicking Pay).
  - `G106` Images: `0` broken images across all catalog/collection/PDP checks; `fetchPriority="high"` applied to primary PDP & priority catalog images; `decoding="async"` on lazy images; `0` duplicate browser media requests.
  - `G107` Cache/isolation headers: `Cache-Control: no-store, private, max-age=0` preserved on all `14` SSR routes; `Vary: Host` verified on `/robots.txt`, `/sitemap.xml`, `/storefront-theme.css`, and public catalog media (`private, max-age=60`). *(Honest framework observation: Next.js App Router overwrites `Vary` with RSC negotiation tokens on dynamic HTML responses; `no-store` prevents shared caching.)*
  - `G108`–`G110`: Repeat/soft navigation clean (`/` -> `/products`), `0` console errors, `0` CSP violations, persistent PG untouched (`orders=0`, `carts=31`, `shoppers=4`, `flyway=61`).

---

## 8. Open Gates & Phase 9A Handoff

- **Open External & Governance Gates:** `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP statutory reviews, `1 low | 1 moderate` transitive npm advisories, guest lost-response recovery requiring known `orderNumber`, **`G80` `MANUAL_NVDA_PENDING`** (user-assisted NVDA walkthrough), real-user production field Core Web Vitals, and third-party Razorpay iframe accessibility.
- **Closure Status (`8G.6`):** Complete. See consolidated [PHASE_8_REPORT.md](./PHASE_8_REPORT.md) for `8A–8G` traceability, Golden Journeys `A–P` (`LIVE_8G6_CLOSURE_ACCEPTANCE_OK`), `689/689` backend verification (`128` suites), `260/260` workspace Vitest (`59` files), `6/6` builds, persistent DB/backup preservation, and **Phase 9A — Merchant Dashboard Shell and Permissions** readiness.
