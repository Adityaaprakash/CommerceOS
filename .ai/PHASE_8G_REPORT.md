# Phase 8G Report — Storefront SEO, Structured Data, Accessibility & Performance (`8G.1`–`8G.3`)

- **Overall Checkpoint Status:** **`8G.1`** Complete & Remotely Verified (`42864b7`, CI `51102851921` `5/5`); **`8G.2`** Implemented & Locally Verified (ready for commit & remote CI); `8G.3`–`8G.6` remain deferred.
- **Starting Baseline:** Phase 8F closure commit `1b52526` (`1b52526cc829de13d414d07b8bda975788afae9b`), remote CI run `51088551568` (`5/5` Passed: Hygiene `12s`, OpenAPI `1m26s`, Frontend `2m10s`, Backend `12m45s`, SCA/SBOM/Trivy `3m20s`), `689/689` backend tests (`128` suites), `239/239` workspace Vitest (`53` files).
- **Schema & Persistent Data:** **`NOT APPLICABLE — SCHEMA UNCHANGED`** (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables).

---

## 1. Checkpoint Matrix (`8G.1`–`8G.3`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8G.1 | Tenant-aware SEO foundation (`lib/seo/{indexing-policy,canonical,metadata,sitemap}.ts`), `env.server.ts` deployment/public-indexing policy (`deploymentEnv`, `allowPublicIndexing`), dynamic `/sitemap.xml` (full cursor-paginated published enumeration, `<sitemapindex>` sharding > `45,000` URLs, `lastmod` strictly from authoritative `publishedAt`, fail-closed `404`/`503`) & `/robots.txt` (RFC 9309 `503` on outage, `Disallow: /` on preview/dev/unavailable, tenant-specific `Sitemap:`), route-aware `proxy.ts` & `bff-proxy.ts` `X-Robots-Tag`, and tenant-branded `generateMetadata` (`title: { absolute }`) across all 6 public routes | Passed (`pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint`, `pnpm test` **`245/245`** across `54` files [`222/222` storefront across `49` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8G1_ACCEPTANCE_OK` **`G01–G18`** `18/18`, `docs/evidence/phase-8g/8g1-seo-verification.json`, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | `42864b7` | `51102851921` (`5/5` Passed: Hygiene `16s`, OpenAPI `1m22s`, Frontend `1m40s`, Backend `18m54s`, SCA/SBOM/Trivy `3m10s`) | Complete |
| 8G.2 | Server-side JSON-LD structured data (`lib/seo/structured-data.ts`, `components/seo/JsonLdScript.tsx` without `dangerouslySetInnerHTML`), `extractRequestCspNonce` (`lib/security/csp.ts`), Open Graph & Twitter/X social preview metadata (`lib/seo/metadata.ts`), and wiring across all 6 public routes (`/`, `/products`, `/collections`, `/collections/[slug]`, `/products/[slug]`, `/pages/[slug]`) with exact INR minor-unit formatting, mandatory add-on pricing inclusion, strict public-media validation, and two-layer XSS escaping under nonce CSP | Passed (`pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint`, workspace Vitest **`251/251`** across `55` files [`228/228` storefront across `50` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8G2_ACCEPTANCE_OK` **`G19–G36`** `18/18`, `docs/evidence/phase-8g/8g2-structured-data-verification.json`, `0` CSP violations, `0` console errors, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | Pending Commit | Pending Push | Locally Verified |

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

## 5. Open Gates & Phase 8G.3 Handoff

- **Open External & Governance Gates:** `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP statutory reviews, `1 low | 1 moderate` transitive npm advisories, and guest lost-response recovery requiring known `orderNumber`.
- **Next Checkpoint (`8G.3`):** Automated `@axe-core/playwright` accessibility auditing across public, PDP, cart, checkout, auth, account, and guest-tracking routes and interactive states (`Kitroom` + `Loomcraft`, desktop/mobile viewports, `#85858E` / `#2563EB` / `#71717A` contrast), baseline capture, remediation, and zero unresolved critical/serious axe violations (`G37`–`G62`).
