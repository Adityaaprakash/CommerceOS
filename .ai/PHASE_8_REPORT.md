# CommerceOS — Phase 8 Closure Report (Customer Storefront `8A`–`8G`)

- **Closure Status:** **PHASE 8 — CUSTOMER STOREFRONT COMPLETE AND ENGINEERING VERIFIED** (Ready for **Phase 9A — Merchant Dashboard Shell and Permissions**).
- **Closure Checkpoint:** **`8G.6`** (final regression, security acceptance, DB/backup preservation, and consolidated documentation).
- **Schema & Database Baseline:** **`V061`** (`61` successful Flyway migrations, `0` failed, **`80`** `FORCE RLS` tables, `0` `TRUNCATE` privileges for `app_runtime`, `8` narrow `DELETE` grants limited to mutable cart/address/catalog-link tables; `<tomcat.version>11.0.29</tomcat.version>` retained for `CVE-2026-118028`).
- **Evidence Corpus:** **`187`** version-controlled evidence artifacts across `docs/evidence/phase-8{a..g}/` (including `8g6-closure-verification.json`).

---

## 1. Complete Phase 8 Sub-Phase Summary (`8A`–`8G`)

| Sub-Phase | Scope | Final Closure Commit | Final CI Run (`5/5`) | Detailed Report |
|---|---|---|---|---|
| **8A** (`8A.1–8A.6`) | Next.js `16.4.6` storefront shell, `@commerceos/ui` `@theme inline` tokens, HMAC-signed BFF proxy, `Path=/` SSR shopper auth, responsive header/drawer/footer, per-request nonce CSP | `e57adfb` | `50285642241` | [PHASE_8A_REPORT.md](./PHASE_8A_REPORT.md) |
| **8B** (`8B.1–8B.6`) | Editorial homepage (`/`), collections (`/collections`, `/collections/[slug]`), policy pages (`/pages/[slug]`, `parse5@8.1.1` AST sanitizer), seller/grievance disclosures, MinIO demo assets, `/storefront-theme.css` | `20dbc21` | `50467952205` | [PHASE_8B_REPORT.md](./PHASE_8B_REPORT.md) |
| **8C** (`8C.1–8C.6`) | Catalog discovery (`/products`), URL-synced faceted filters, sort, debounced global search autocomplete (`429` cooldown), cursor pagination, collection-locked discovery | `0d49562` | `50502339825` | [PHASE_8C_REPORT.md](./PHASE_8C_REPORT.md) |
| **8D** (`8D.1–8D.6`) | Domain-neutral PDP (`/products/[slug]`), `4:5` gallery & dialog, multi-axis variant matrix & `inStock`, `cm`/`in` size guides, customization + server preview, PIN serviceability, `Phase8ECartHandoff`, sticky mobile purchase bar | `ef91002` | `50638616079` | [PHASE_8D_REPORT.md](./PHASE_8D_REPORT.md) |
| **8E** (`8E.1–8E.6`) | Guest/shopper cart sessions, `CartDrawer` & `/cart`, guest-first `/checkout`, coupons, server quotes, `QUOTE_CHANGED` delta banner, COD & Razorpay lifecycle, `303` callback validation, pending UPI polling, `/checkout/confirmation` | `3ba6955` | `50837337390` | [PHASE_8E_REPORT.md](./PHASE_8E_REPORT.md) |
| **8F** (`8F.1–8F.6`) | Shopper auth (`/auth/*`), guest cart merge, protected `/account/**`, profile & addresses, orders & split shipments, invoices, HMAC-SHA256 guest OTP `/track`, cancellations, returns, persisted ClamAV-scanned return evidence, exchanges, DPDP privacy requests, Tomcat `11.0.29` pin (`c970459`) | `1b52526` | `51088551568` | [PHASE_8F_REPORT.md](./PHASE_8F_REPORT.md) |
| **8G** (`8G.1–8G.6`) | Tenant SEO & canonicals, dynamic `/sitemap.xml` & `/robots.txt`, JSON-LD + Open Graph/Twitter, `@axe-core/playwright@4.14.1` remediation, manual keyboard/reflow UX hardening, React `cache()` & media/LCP optimization, final closure | See Section 2 | See Section 2 | [PHASE_8G_REPORT.md](./PHASE_8G_REPORT.md) |

---

## 2. Phase 8G Checkpoint Matrix (`8G.1`–`8G.6`)

| Checkpoint | Scope | Git Commit | Remote CI Run | Status |
|---|---|---|---|---|
| **8G.1** | SEO metadata, canonical URLs, dynamic `/sitemap.xml` & `/robots.txt`, preview/private `X-Robots-Tag` (`G01–G18`) | `42864b7` | `51102851921` (`5/5` Passed) | Closed |
| **8G.2** | JSON-LD structured data, Open Graph/Twitter social metadata, two-layer XSS escaping (`G19–G36`) | `d796e20` | `51255295911` (`5/5` Passed) | Closed |
| **8G.3** | `@axe-core/playwright@4.14.1` (`pnpm test:a11y`), `24` serious -> **`0`/`0`/`0`/`0`** across `55` states / `30` routes (`G37–G62`) | `eb994d3` | `51261769351` (`5/5` Passed) | Closed |
| **8G.4** | Keyboard walkthrough (`verify-8g4.mjs`), readable variant labels, `CartProvider` `preserveError`, skip-link focus, `/dev/ui-preview` `404` (`G63–G79`, `G81–G88` PASS; `G80` `MANUAL_NVDA_PENDING`) | `f84590b` | `51270934696` (`5/5` Passed) | Closed (`G80` pending) |
| **8G.5** | Performance harness (`pnpm test:perf`), per-request `request-cache.ts`, `private, max-age=60` public media, `MediaFrame` LCP priority; dup SSR `33 -> 14` (`G89–G110`) | `02a7b6a` | `51278299351` (`5/5` Passed) | Closed |
| **8G.6** | Golden Journeys `A–P` (`LIVE_8G6_CLOSURE_ACCEPTANCE_OK`), full backend `mvnw clean verify`, `openapi:check`, workspace gates, DB/backup audit, closure report | Closure Commit | Pending Push | Locally Verified |

---

## 3. Final Verified Test, Security & Build Totals (`8G.6`)

| Gate | Verified Result |
|---|---|
| Backend Maven (`mvnw clean verify`) | **`689/689`** tests across **`128`** Surefire suites (`0` failures, `0` errors, `0` skipped) |
| Backend Quality | Spotless clean (`7` format + `889` Java), Checkstyle **`0`** violations, Spring Modulith DAG clean |
| Backend Packaging & SBOM | Bootable JAR **`102,517,716`** bytes; CycloneDX BOM v1.5 **`184`** components |
| OpenAPI Contract Drift (`pnpm openapi:check`) | **Passed** (`OpenApiContractSyncTest` `1/1` + `@hey-api/openapi-ts` synchronized) |
| Workspace Vitest (`pnpm test`, unchanged since `8G.5`) | **`260/260`** across **`59`** files (`api-client 8`, `validation 7`, `ui 5`, `platform-admin 1`, `merchant-dashboard 2`, `storefront 237` across `54` files) |
| Workspace Build (`pnpm build`, unchanged since `8G.5`) | **`6/6`** workspace projects succeeded (`29` Next.js page routes + `4` route handlers) |
| Formatting / Peers / Types / Lint | `prettier --check .` clean, `pnpm -r peers check` clean, `pnpm -r typecheck` **`6/6`**, `eslint .` **`0`** errors / **`0`** warnings, `git diff --check` clean |
| Dependency Audit (`pnpm audit --audit-level=high`) | **Passed** (`0` high/critical; `1 low \| 1 moderate` transitive advisories) |
| Automated Accessibility (`pnpm test:a11y`, `8G.4` code) | **`0` critical / `0` serious / `0` moderate / `0` minor** across `55` states / `30` routes / `2` tenants / `320–1440px` |
| Performance Lab (`pnpm test:perf`, `8G.5` code) | **`LIVE_8G5_PERFORMANCE_OK`** `13/13` gates; dup SSR `33 -> 14` (`-58%`); `LCP 276–516ms`; `CLS = 0`; post-hydration `INP` lab `16–176ms`; `0` Razorpay hits before Pay |
| End-to-End Closure (`verify-8g6.mjs`) | **`LIVE_8G6_CLOSURE_ACCEPTANCE_OK`** (`A–P` `16/16` PASS; clone persisted `3` exact orders; `0` console errors; `0` CSP violations) |

---

## 4. Golden Journeys `A–P` & Security Invariants (`verify-8g6.mjs`)

| Journey | Scenario Verified | Status |
|---|---|---|
| **A** | Kitroom & Loomcraft independent branding, `/robots.txt`, `/sitemap.xml` cross-tenant isolation, `Organization` JSON-LD, zero `"CommerceOS Storefront"` leakage | **PASS** |
| **B** | Unknown host (`unknown.commerceos.local`) returns HTTP `404`, `noindex`, and `/robots.txt` `Disallow: /` | **PASS** |
| **C** | `/products?sort=PRICE_ASC` emits `noindex, follow` (non-canonical discovery protection) | **PASS** |
| **D** | Cross-tenant `/collections/natural-canvas` on Kitroom returns HTTP `404` | **PASS** |
| **E** | PDP `/products/meridian-track-shell-jacket` emits `Product` JSON-LD and MinIO-backed `og:image` (`HTTP 200`) | **PASS** |
| **F** | Draft product returns HTTP `404` and is excluded from `/sitemap.xml` | **PASS** |
| **G** | `/cart` displays human-readable variant labels (`Size: M · Color: Obsidian`), zero raw UUID `optionSignature` | **PASS** |
| **H** | Guest `PREPAID` checkout (`201`) + `Idempotency-Key` replay after `cos_guest_cart` clear (`401`) prevents duplicate orders | **PASS** |
| **I** | Guest `COD` checkout (`201`, `CONFIRMED`, disposable clone only) | **PASS** |
| **J** | Forged `?paymentStatus=captured` on `/checkout/confirmation` does not falsely show paid/confirmed | **PASS** |
| **K** | Shopper registration, email verification, login, and guest cart merge (`1` item merged cleanly) | **PASS** |
| **L** | Unauthenticated `/account` redirects (`307`); authenticated address creation renders cleanly | **PASS** |
| **M** | Authenticated `COD` order + `Idempotency-Key` replay matches exact `orderId`; `/account/orders/[orderId]` renders readable labels | **PASS** |
| **N** | Guest `/track` HMAC-SHA256 OTP (`202` challenge -> wrong OTP rejected -> valid OTP `200`) + guest GST invoice blocked (`403`) | **PASS** |
| **O** | Cancellation request (`200`) + `/account/privacy` protected (`307`/`noindex`) | **PASS** |
| **P** | Default-deny BFF (`/merchant/orders`, `/platform/tenants`, `/auth/mfa/enroll`, `/webhooks/razorpay` all `403`), spoofed `X-Tenant-Id`/`X-Forwarded-Host` rejected/ignored, strict nonce CSP (no `unsafe-inline`/`unsafe-eval`), Razorpay scoped strictly to `/checkout/**`, `/dev/ui-preview` `404` + `noindex`, `no-store` on SSR routes, `0` console/CSP errors | **PASS** |

---

## 5. Persistent Database & Backup Preservation

- **Compose PostgreSQL (`commerceos-postgres`, healthy):** `flyway_ok=61`, `flyway_max=061`, `flyway_failed=0`, `force_rls=80`, `orders=0`, `carts=31`, `shoppers=4`, `tenants=2`, `published_products=9`.
- **External Backups (`C:\Projects\commerceos-backups\`, untouched):**
  - `commerceos-pre-7d6-v055-20261216.sql` — `1,001,642` bytes
  - `commerceos-pre-7e6-v059-20261217.sql` — `537,525` bytes
- **Compose Services Running:** `commerceos-postgres`, `commerceos-redis`, `commerceos-minio` (all healthy; zero stray disposable containers).

---

## 6. Open External, Governance & Manual Verification Gates (Explicitly Preserved)

1. **`G80` `MANUAL_NVDA_PENDING`** — NVDA screen-reader binary unavailable on automated host; reproducible manual walkthrough documented in [PHASE_8G_REPORT.md](./PHASE_8G_REPORT.md) Section 6.
2. **`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`** — Live Razorpay TEST credentials not configured in `.env`.
3. **`REAL_SHIPROCKET_VERIFICATION_PENDING`** — Live Shiprocket integration verification deferred.
4. **`REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`** — Production transactional email sender verification deferred.
5. **Repository / Statutory / Infra Gates:** `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP statutory reviews, production cloud/KMS/S3/email infrastructure.
6. **Known Non-Blocking Residual Items:** `1 low | 1 moderate` transitive npm advisories, real-user production field Core Web Vitals (post-launch telemetry), third-party Razorpay Checkout iframe accessibility, and guest lost-response order recovery requiring a known `orderNumber`.

---

## 7. Next Phase Handoff

**Phase 9A — Merchant Dashboard Shell and Permissions (`apps/merchant-dashboard`)** is ready to begin (Vite app, `@commerceos/ui`, `X-Tenant-Id` workspace switcher purging TanStack Query caches on switch, `MFA_ENROLL_REQUIRED` gate, `__Host-cos_merchant` + CSRF). No Phase 9A work was started in Phase 8.
