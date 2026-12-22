# Phase 8G Report — Storefront SEO, Structured Data, Accessibility & Performance (`8G.1`–`8G.3`)

- **Overall Checkpoint Status:** **`8G.1`** Implemented & Locally Verified (ready for commit & remote CI); `8G.2`–`8G.6` remain deferred.
- **Starting Baseline:** Phase 8F closure commit `1b52526` (`1b52526cc829de13d414d07b8bda975788afae9b`), remote CI run `51088551568` (`5/5` Passed: Hygiene `12s`, OpenAPI `1m26s`, Frontend `2m10s`, Backend `12m45s`, SCA/SBOM/Trivy `3m20s`), `689/689` backend tests (`128` suites), `239/239` workspace Vitest (`53` files).
- **Schema & Persistent Data:** **`NOT APPLICABLE — SCHEMA UNCHANGED`** (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables).

---

## 1. Checkpoint Matrix (`8G.1`–`8G.3`)

| Checkpoint | Implementation | Tests & Verification | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|---|
| 8G.1 | Tenant-aware SEO foundation (`lib/seo/{indexing-policy,canonical,metadata,sitemap}.ts`), `env.server.ts` deployment/public-indexing policy (`deploymentEnv`, `allowPublicIndexing`), dynamic `/sitemap.xml` (full cursor-paginated published enumeration, `<sitemapindex>` sharding > `45,000` URLs, `lastmod` strictly from authoritative `publishedAt`, fail-closed `404`/`503`) & `/robots.txt` (RFC 9309 `503` on outage, `Disallow: /` on preview/dev/unavailable, tenant-specific `Sitemap:`), route-aware `proxy.ts` & `bff-proxy.ts` `X-Robots-Tag`, and tenant-branded `generateMetadata` (`title: { absolute }`) across all 6 public routes | Passed (`pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` `6/6`, `pnpm lint`, `pnpm test` **`245/245`** across `54` files [`222/222` storefront across `49` files], `pnpm build` `6/6`, `pnpm audit --audit-level=high` [`1 low \| 1 moderate`], `git diff --check`, `LIVE_8G1_ACCEPTANCE_OK` **`G01–G18`** `18/18`, `docs/evidence/phase-8g/8g1-seo-verification.json`, persistent PG untouched at `V061` / `orders=0` / `carts=31` / `shoppers=4`) | Pending Commit | Pending Push | Locally Verified |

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

## 4. Open Gates & Phase 8G.2 Handoff

- **Open External & Governance Gates:** `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP statutory reviews, `1 low | 1 moderate` transitive npm advisories, and guest lost-response recovery requiring known `orderNumber`.
- **Next Checkpoint (`8G.2`):** JSON-LD structured data (`Organization`, `WebSite`, `BreadcrumbList`, `Product` / `Offer` / `AggregateOffer` with minor-unit paise accuracy and customization pricing boundaries), Open Graph & social card metadata, and safe nonce-CSP JSON-LD serialization (`G19`–`G36`).
