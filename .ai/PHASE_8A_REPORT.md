# Phase 8A Completion Report — Next.js Storefront Shell (`8A.1`–`8A.6`)

- **Overall Completion Status:** **Engineering Complete (`8A.1`–`8A.6`)** — All six internal Phase 8A checkpoints are implemented, locally verified against live Spring Boot (`V061`) + PostgreSQL (`16.15-alpine`) + Redis (`7.4.12-alpine`) + multi-instance Next.js `16.4.6` production builds, and checked through `pnpm openapi:check`, `pnpm peers check`, `pnpm format:check`, `pnpm lint`, `pnpm typecheck`, `pnpm test` (`74/74`), `pnpm build` (`6/6`), and `pnpm audit --audit-level=high`. Phase `8B` has **not** started.

| Checkpoint | Implementation | Tests | Git | CI | Status |
|---|---|---|---|---|---|
| 8A.1 | Complete | Passed (`3` files / `16/16` `@commerceos/storefront` Vitest tests; `34/34` workspace Vitest tests across `6` projects; `next typegen && tsc --noEmit`, `next build`, `eslint .`, `prettier --check .`, zero server-only symbols in `.next/static`) | Pushed (`a23552d`) | Passed (`5/5` CI `50255921851`) | Closed |
| 8A.2 | Complete | Passed (`5/5` `@commerceos/ui` + `19/19` `@commerceos/storefront` = `41/41` workspace Vitest across `6` projects; `pnpm typecheck`, `pnpm lint`, `pnpm build`, `pnpm format:check`; Playwright Chromium verified `0` horizontal overflow at `320px`/`360px`/`768px`/`1440px`, Dialog/Drawer Escape & focus restoration, `@theme inline` per-tenant CSS variable scoping, and `/dev/ui-preview` production `404` fail-closed) | Pushed (`c6cc883`) | Passed (`5/5` CI `50259714216`) | Closed |
| 8A.3 | Complete | Passed (`6` files / `30/30` `@commerceos/storefront` Vitest tests; `52/52` workspace Vitest tests across `6` projects; live Spring Boot `V061` + PostgreSQL/Redis/MinIO + Next.js BFF verified `kitroom.commerceos.local` `200`, `loomcraft.commerceos.local` `200`, spoofed `X-Internal-Tenant-Host` stripped, `unknown.commerceos.local` `404`, `/api/v1/merchant/orders` `403`, `POST` `405`, forged backend signature `403`, `Cache-Control: no-store, private, max-age=0`; Playwright `8a3-*.png` verified) | Pushed (`6db93c9`) | Passed (`5/5` CI `50265010465`) | Closed |
| 8A.4 | Complete | Passed (`9` files / `43/43` `@commerceos/storefront` Vitest tests; `65/65` workspace Vitest tests across `6` projects; `pnpm typecheck`, `pnpm lint`, `pnpm build`, `pnpm format:check`; live Spring Boot `V061` + PostgreSQL + Next.js verified `GET /api/v1/auth/csrf` `200`, invalid/cross-origin CSRF `403`, `POST /api/v1/auth/login` `200` with `Path=/; HttpOnly; SameSite=Lax`, authenticated SSR HTML zero-flash & zero-token-leakage, Playwright hydration parity, Kitroom-on-Loomcraft cross-tenant session isolation `authenticated=false`, and `POST /api/v1/auth/logout` `204` revocation) | Pushed (`5c4eadb`) | Passed (`5/5` CI `50273542453`) | Closed |
| 8A.5 | Complete | Passed (`10` files / `48/48` `@commerceos/storefront` Vitest tests; `70/70` workspace Vitest tests across `6` projects; `pnpm typecheck`, `pnpm lint`, `pnpm build`, `pnpm format:check`; live Spring Boot `V061` + Next.js production server + Playwright Chromium verified Kitroom & Loomcraft responsive header/mobile drawer/footer, `0px` horizontal overflow at `320px/360px/390px/768px/1024px/1440px`, Escape focus restoration, authenticated `Asha QA` + `Sign out`, and `8` screenshots under `docs/evidence/phase-8a/8a5-*.png`) | Pushed (`91122da`) | Passed (`5/5` CI `50279037843`) | Closed |
| 8A.6 | Complete | Passed (`11` files / `52/52` `@commerceos/storefront` Vitest tests; `74/74` workspace Vitest tests across `6` projects; `pnpm openapi:check`, `pnpm peers check`, `pnpm format:check`, `pnpm lint`, `pnpm typecheck` `6/6`, `pnpm build` `6/6`, `pnpm audit --audit-level=high` exit `0`; live multi-instance `next start` `3106`/`3107`/`3108` + Spring Boot `V061` + Playwright Chromium verified rotating nonces, zero CSP violations on `/` and `/[...slug]` `404`, inline XSS blocking, Zod `jitless` CSP safety, 20-request concurrent cross-instance isolation, outage recovery, logout revocation, `320px` overflow `0px`, a11y smoke, `17` static bundle files `0` leaks) | Pending Closure Commit | Pending Closure CI | Ready for Closure Commit |

## 8A.1 — Next.js Skeleton & Package Integration

- **Framework & Workspace Versions Preserved:** `next@16.4.6` (Turbopack), `react@19.3.1`, `react-dom@19.3.1`, `tailwindcss@4.3.5`, `typescript@6.0.3`, `vitest@5.1.2`, `eslint@10.16.0`, `prettier@3.8.1`, `lucide-react@1.83.0`.
- **Storefront Directory Structure (`apps/storefront`):**
  - `next.config.ts` (`output: "standalone"`, `poweredByHeader: false`, `transpilePackages: ["@commerceos/ui", "@commerceos/api-client", "@commerceos/validation"]`)
  - `src/app/{layout.tsx, page.tsx, error.tsx, not-found.tsx, globals.css}` (`layout.tsx` and `page.tsx` remain Server Components with `dynamic = "force-dynamic"` and non-indexable foundation metadata; `error.tsx` is a Client Component boundary with `role="alert"` and zero secret/stack leakage; `not-found.tsx` is a neutral Server Component 404 shell)
  - `src/lib/config/{env.public.ts, env.server.ts}` (strict separation between `NEXT_PUBLIC_*` public relative API path validation and server-only `STOREFRONT_BACKEND_ORIGIN`, Base64 32-byte `COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET`, `COMMERCEOS_TENANCY_BASE_DOMAIN`, trusted proxy flags, and bounded timeout validation; production fails closed on missing secrets/origin; runtime guard prevents browser execution)
  - `src/lib/api/{errors.ts, browser-client.ts, server-client.ts}` (normalized `StorefrontApiError` / `ProblemDetails`, browser same-origin client using `@commerceos/api-client` `createApiClientConfig` + `createPublicStorefrontRequestInit` + `buildStorefrontProductsQuery`, and request-scoped `createServerBackendClient` with zero global mutable tenant state, `cache: "no-store"`, `redirect: "manual"`, bounded `AbortController` timeouts, path-traversal/SSRF guard, reserved internal header stripping, and no automatic mutation retries)
  - `.env.example` updated with documented `[PUBLIC]` vs `[SERVER-ONLY]` storefront configuration placeholders.
- **Next Unfinished Requirement:** Commit, push, and verify remote CI for `8A.1`, then begin `8A.2` (design tokens, typography, and shared UI primitives).

## 8A.2 — Design Tokens, Typography & Shared UI Primitives

- **Semantic Design Tokens (`packages/ui/src/styles/tokens.css`):**
  - Preserved all existing surface/ink/border/feedback tokens (`--cos-border-strong: #85858e`, `--cos-focus: #2563eb`, `prefers-reduced-motion`) and extended with `--cos-surface-elevated`, `--cos-surface-overlay`, `--cos-border-hover`, `--cos-secondary-*`, `--cos-disabled-*`, `--cos-font-display`, `--cos-font-mono`, radii (`--cos-radius-input/button/card/modal`), popover/modal shadows, z-index scale, motion durations/easing, `.cos-tabular` (`tabular-nums`), and `scroll-padding-bottom: 5rem`.
  - Switched `@theme` to `@theme inline` so tenant-scoped `--cos-accent`, `--cos-on-accent`, `--cos-accent-ink`, and `--cos-font-sans` CSS variables resolve dynamically per subtree rather than locking to `:root`.
- **White-Label Theme Readiness (`packages/ui/src/theme/storefrontTheme.ts`):**
  - Implemented `resolveSafeStorefrontTheme` with strict `#RRGGBB` validation, WCAG `>= 4.5:1` contrast verification (`computeContrastRatio`), protected `--cos-accent-ink` / `--cos-focus` safeguards, whitelisted `GEIST | INTER | SYSTEM` font stacks, and immutable per-render CSS variable maps (zero global mutable state, zero arbitrary CSS/JS/HTML injection).
- **Shared Primitives (`packages/ui/src/components/`):**
  - `Typography.tsx`: `Heading` (`display | page | section | card` decoupled from semantic `as`), `Text` (`body | bodySm | muted | subtle | label | caption` + `tabular`).
  - `Layout.tsx`: `Container`, `Section`, `Stack`, `Inline`, `Grid` (`1 | 2 | 3 | 4 | commerce`), `Divider`, `VisuallyHidden`.
  - `Button.tsx` & `Link.tsx`: extended `Button` with `size="icon"` (`44x44`), `loading`/`loadingText`/`aria-busy`, and added `TextLink`.
  - `FormControls.tsx`: `Field`, `FieldLabel`, `FieldDescription`, `FieldError`, `Input`, `Textarea`, `Select`, `Checkbox`, `Radio`, `RadioGroup` with `useId()` label/description/error associations, required indicators, `border-strong`, and paste preservation.
  - `Overlay.tsx` & `Feedback.tsx`: accessible `Dialog` & `Drawer` (focus trap, Escape dismissal, scroll lock, focus restoration), `Tooltip`, `Alert`, `Toast`, `Skeleton` (`aria-hidden`), `LoadingIndicator`, `EmptyState`, `ErrorState`.
  - `CommercePrimitives.tsx`: `PriceDisplay` & `formatMinorCurrency` (integer paise `en-IN` INR without float arithmetic), `MediaFrame` (`4/5`, `1/1`, `16/9`), `Breadcrumb`, `AvailabilityBadge`, `PaginationControls`.
- **Dev Preview & Visual Evidence (`apps/storefront/src/app/dev/ui-preview/`, `docs/evidence/phase-8a/`):**
  - Gated `/dev/ui-preview` (`notFound()` in production unless `STOREFRONT_ALLOW_UI_PREVIEW=true`, `robots: noindex, nofollow`).
  - Verified Playwright Chromium renders at `320px`, `360px`, `768px`, `1440px` (`0px` horizontal overflow), interactive Dialog/Drawer Escape & focus restoration, and scoped accent theme rendering (`8a2-preview-desktop-1440.png`, `8a2-preview-mobile-360.png`, `8a2-preview-dialog-theme.png`).
  - *Limitation:* Automated Vitest/Playwright checks verify component semantics, focus management, contrast math, and layout overflow, not full storefront-wide WCAG 2.2 AA audit (deferred to Phase `8G`).
- **Next Unfinished Requirement:** Commit, push, and verify remote CI for `8A.2`, then begin `8A.3` (tenant-aware BFF proxy and signed host resolution).

## 8A.3 — Tenant-Aware BFF & Signed Host Resolution

- **Server-Only BFF Architecture (`apps/storefront/src/app/api/[...path]/route.ts`, `src/lib/tenant/bff-proxy.ts`, `src/lib/tenant/proxy-policy.ts`):**
  - Single restricted public storefront proxy gateway permitting `GET` only across the exact `StorefrontController` public read families: `/api/v1/storefront/{config, pages/{slug}, products, products/{slug}, collections, collections/{slug}, search/suggestions, media/{mediaId}}`.
  - Rejects unsupported methods (`405`), merchant/platform/internal/actuator/deferred auth-checkout-cart paths (`403`/`404`), encoded path traversal (`%2e`, `%2f`, `%5c`, `..`), `?tenantId=` overrides (`403`), arbitrary query parameters (`400`), and upstream redirects (`redirect: "manual"` -> `502`).
  - Streams JSON or validated `image/jpeg`/`image/png` (`Content-Security-Policy: default-src 'none'`) with `Cache-Control: no-store, private, max-age=0`, `Pragma: no-cache`, `Vary: Host`, `X-Content-Type-Options: nosniff`.
- **HMAC Signing & Host Normalization (`src/lib/security/hmac.ts`, `src/lib/tenant/host-normalization.ts`, `src/lib/security/headers.ts`, `src/lib/tenant/host-resolution.ts`):**
  - Conforms strictly to Spring Boot `InternalHostSignatureVerifier` (`STOREFRONT_HOST\n<METHOD>\n<URI_PATH>\n<EPOCH_SECONDS>\n<NORMALIZED_HOST>` HMAC-SHA256 hex with Base64 >= 32-byte server-only `COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET`, emitting `X-Internal-Tenant-Host`, `X-Internal-Tenant-Timestamp`, `X-Internal-Tenant-Signature`) and `HostnameNormalizer` (IDNA ASCII, lowercase, port strip, IPv4/TLD/trailing-dot/multi-host rejection).
  - Strips all browser-supplied `X-Internal-Tenant-*`, `X-Tenant-Id`, `X-Forwarded-*`, `Cookie`, `Authorization`, and `X-CSRF-Token` headers case-insensitively; ignores `X-Forwarded-Host` unless `STOREFRONT_TRUST_FORWARDED_HOST=true` from an allowed proxy host.
- **Bootstrap, Unavailable Store & Concurrent Isolation (`src/lib/tenant/bootstrap.ts`, `src/app/page.tsx`, `src/components/`):**
  - SSR root (`force-dynamic`) resolves tenant config per request with `cache: "no-store"` (zero module-level tenant state); maps unknown/unpublished/403-`TENANCY_NOT_RESOLVED` hosts to neutral `404` `UnavailableStoreView`, and backend `5xx`/network failures to `StorefrontServiceErrorView`.
- **Live Backend Integration & Visual Evidence (`docs/evidence/phase-8a/8a3-*.png`):**
  - Verified against live Spring Boot `V061` JAR + Compose PostgreSQL/Redis/MinIO: `kitroom.commerceos.local` (`200`), `loomcraft.commerceos.local` (`200`), spoofed `X-Internal-Tenant-Host` stripped, `unknown.commerceos.local` (`404`), `/api/v1/merchant/orders` (`403`), `POST` (`405`), forged backend signature (`403`), and Playwright captures (`8a3-kitroom-desktop-1440.png`, `8a3-kitroom-mobile-360.png`, `8a3-loomcraft-desktop-1440.png`, `8a3-unknown-unavailable.png`, `8a3-backend-down-error.png`).
  - Zero backend production files modified; no database migrations or OpenAPI changes required.
- **Deferred Work:** `8A.4` (SSR cookies, shopper auth, CSRF & error normalization), `8A.5` (responsive header, footer & navigation), `8A.6` (strict CSP closure & full 8A sign-off).

## 8A.4 — SSR Cookies, Shopper Authentication & API Error Handling

- **Approved Shopper Auth BFF Policy (`src/lib/tenant/proxy-policy.ts`, `src/lib/tenant/bff-proxy.ts`):**
  - Narrowly permitted `GET /api/v1/auth/csrf`, `GET /api/v1/auth/session`, `POST /api/v1/auth/login` (16 KB JSON limit), and `POST /api/v1/auth/logout` (1 KB limit) while keeping `/api/v1/auth/{register,mfa,workspaces}`, `/api/v1/account/*`, `/api/v1/cart/*`, `/api/v1/checkout/*`, `/api/v1/merchant/*`, `/api/v1/platform/*`, and `/actuator/*` blocked (`403`).
- **SSR Cookie & CSRF Security (`src/lib/security/cookies.ts`, `src/lib/security/csrf.ts`):**
  - Forwards strictly allowlisted shopper cookies (`__Host-cos_shopper`, `cos_shopper`, `__Host-cos_shopper_csrf`, `cos_shopper_csrf`) and discards unrelated/merchant/platform cookies.
  - Parses multiple `Set-Cookie` headers via `getSetCookie()`, strips `Domain=`, enforces `Path=/`, `HttpOnly`, `SameSite=Lax`, and preserves `Secure` (`__Host-` prefix).
  - Enforces exact same-origin `Origin`/`Referer` validation and `X-CSRF-Token` presence on BFF mutations before forwarding to Spring Boot (`TenantHostResolver` + `AudienceResolver` + `CsrfTokenService`).
- **Zero-Flash SSR Session Resolution (`src/lib/tenant/session-resolver.ts`, `src/lib/auth/session-types.ts`, `src/components/auth/`):**
  - Resolves `ANONYMOUS`, `AUTHENTICATED`, `SESSION_EXPIRED`, and `AUTH_UNAVAILABLE` states on SSR with `cache: "no-store"` (zero backend call when no shopper cookie exists; never misrepresents backend outage as logout; never serializes `userId`, `csrfToken`, or raw session tokens into SSR HTML props).
  - `ShopperSessionProvider` initializes client state directly from SSR props with zero hydration flash.
- **Unified API Error Normalization (`src/lib/api/errors.ts`, `browser-client.ts`, `server-client.ts`):**
  - Handles `application/problem+json` and JSON errors across `400/401/403/404/409/422/429/5xx`, `Retry-After`, network/timeout/abort/malformed failures, and redacts stack traces/SQL/JDBC/internal URLs/secrets.
- **Commit & CI:** Committed at `5c4eadb` and verified `5/5` remote GitHub Actions jobs (`50273542453`).

## 8A.5 — Responsive Storefront Header, Footer & Navigation

- **Tenant-Aware Navigation & Footer Mapping (`apps/storefront/src/lib/navigation/storefront-navigation.ts`):**
  - Sanitizes navigation and footer links via `sanitizeStorefrontHref` (relative `/` paths only; blocks protocol-relative `//`, control characters, backslashes, `javascript:`, `data:`, `vbscript:`, and `file:` URLs).
  - Resolves display brand (`resolveStorefrontBrandName`), derives bounded primary navigation (`<= 8` validated items with top-level category fallback when `config.navigation` is empty, without fabricating dead cart/search/auth destinations), and populates footer columns strictly from real published `publishedPageSlugs`, `showPolicyLinks`, and merchant support/legal/grievance metadata.
- **Responsive Layout Shell (`apps/storefront/src/components/layout/` & `PublishedStorefrontShell.tsx`):**
  - Server Components (`StorefrontLayout.tsx`, `StorefrontHeader.tsx`, `StorefrontBrand.tsx`, `PrimaryNavigation.tsx`, `StorefrontFooter.tsx`) wrap `<main id="main-content" tabIndex={-1}>` with a skip-to-content link and tenant-scoped CSS custom properties.
  - Client Components remain minimal and strictly scoped: `MobileNavigation.tsx` (`44x44` trigger, shared `@commerceos/ui` `Drawer` with Escape dismissal, scroll lock, and trigger focus restoration) and `StorefrontAccountAction.tsx` (zero-flash SSR-hydrated `ANONYMOUS` / `AUTHENTICATED` + working `Sign out` via `createBrowserStorefrontClient` / `SESSION_EXPIRED` / `AUTH_UNAVAILABLE` states without dead `/auth/login` links or email/token leakage).
- **Verification & Visual Evidence (`docs/evidence/phase-8a/8a5-*.png`):**
  - Passed `10` files / `48/48` `@commerceos/storefront` Vitest tests (`70/70` workspace Vitest tests across `6` projects), `pnpm typecheck`, `pnpm lint`, `pnpm format:check`, and `pnpm build` across `6` projects.
  - Executed Playwright Chromium against live Spring Boot `V061` + Next.js production server: confirmed `0px` horizontal overflow (`scrollWidth === clientWidth`) across `320px`, `360px`, `390px`, `768px`, `1024px`, `1440px`, Escape drawer focus restoration, authenticated `Asha QA` + `Sign out` header parity, and visually inspected all `8` screenshots (`8a5-kitroom-desktop-1440.png`, `8a5-kitroom-mobile-360.png`, `8a5-kitroom-mobile-menu.png`, `8a5-loomcraft-desktop-1440.png`, `8a5-loomcraft-mobile-390.png`, `8a5-authenticated-header.png`, `8a5-anonymous-header.png`, `8a5-footer-mobile.png`).
- **Commit & CI:** Committed at `91122da` and verified `5/5` remote GitHub Actions jobs (`50279037843`).

## 8A.6 — Security Hardening, Testing & Phase 8A Closure

### 1. Architecture Summary (`8A.1`–`8A.6`)

- **Storefront App (`apps/storefront`):** `next@16.4.6` (Turbopack, `output: "standalone"`, `poweredByHeader: false`), `react@19.3.1`, App Router with request-scoped dynamic SSR (`src/app/page.tsx`, `src/app/[...slug]/page.tsx`, `src/app/not-found.tsx`, `src/app/error.tsx`, `src/app/dev/ui-preview/page.tsx`), and single BFF gateway (`src/app/api/[...path]/route.ts`).
- **Shared Packages:** Reuses `@commerceos/ui` (`packages/ui/src/styles/tokens.css`, `storefrontTheme.ts`, `Typography`, `Layout`, `Button`, `Link`, `FormControls`, `Overlay`, `Feedback`, `CommercePrimitives`), `@commerceos/api-client` (generated OpenAPI types and transport helpers), and `@commerceos/validation` (`z.config({ jitless: true })` so Zod v4 schemas never evaluate `Function("")` under strict browser CSP).
- **Tenant Resolution & HMAC Signing (`src/lib/tenant/`, `src/lib/security/hmac.ts`, `headers.ts`):** Normalizes hosts per backend `HostnameNormalizer`, strips browser `X-Internal-Tenant-*`, `X-Tenant-Id`, `X-Forwarded-*`, `Cookie`, and `Authorization` headers case-insensitively, ignores untrusted `X-Forwarded-Host`, rejects client `X-Tenant-Id` overrides, and computes per-request HMAC-SHA256 signatures over `STOREFRONT_HOST\n<METHOD>\n<URI_PATH>\n<EPOCH_SECONDS>\n<NORMALIZED_HOST>` using server-only `COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET`.
- **SSR Session, Cookies, CSRF & Error Normalization (`src/lib/security/cookies.ts`, `csrf.ts`, `src/lib/tenant/session-resolver.ts`, `src/components/auth/ShopperSessionProvider.tsx`, `src/lib/api/errors.ts`):** Strict allowlist for shopper cookies (`__Host-cos_shopper`, `cos_shopper`, `__Host-cos_shopper_csrf`, `cos_shopper_csrf`), `Domain=` stripping, `Path=/` enforcement, `HttpOnly` preservation, exact `Origin`/`Referer` + `X-CSRF-Token` validation, zero-flash SSR `ANONYMOUS` / `AUTHENTICATED` / `SESSION_EXPIRED` / `AUTH_UNAVAILABLE` states without credential serialization, and `application/problem+json` error normalization across `400/401/403/404/409/422/429/5xx` + diagnostic redaction.
- **Header, Footer & Navigation (`src/components/layout/`, `src/lib/navigation/storefront-navigation.ts`):** Server Components (`StorefrontLayout`, `StorefrontHeader`, `StorefrontBrand`, `PrimaryNavigation`, `StorefrontFooter`) wrap skip-to-content + `<main id="main-content">`, with minimal Client Components (`MobileNavigation`, `StorefrontAccountAction`), strict relative `/` link sanitization, and `prefetch={false}` on unbuilt deferred Phase `8B`/`8C` targets.

### 2. Strict CSP & Security Headers (`src/proxy.ts`, `src/lib/security/csp.ts`, `StorefrontLayout.tsx`)

- **Enforced Per-Request Nonce CSP:** `src/proxy.ts` generates a fresh 128-bit CSPRNG Base64 nonce per request via `generateCspNonce()` and enforces:
  - `default-src 'self'`
  - `script-src 'self' 'nonce-<per-request>' 'strict-dynamic'` (adds `'unsafe-eval'` strictly when `NODE_ENV === "development"`; zero `'unsafe-inline'`, zero `'unsafe-eval'`, zero wildcards, zero Razorpay origins in production)
  - `style-src 'self' 'nonce-<per-request>'` (zero `'unsafe-inline'`) — `StorefrontLayout` injects sanitized per-tenant theme variables (`#RRGGBB` + allowlisted font stacks) inside `<style nonce={cspNonce}>` scoped to `[data-cos-theme-scope="storefront"]` rather than inline `style=` attributes on SSR responses
  - `img-src 'self' blob: data:; media-src 'self'; font-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'; frame-ancestors 'none'`
  - `upgrade-insecure-requests` and `Strict-Transport-Security: max-age=31536000; includeSubDomains` emitted strictly on production HTTPS boundaries (`!isDev && isHttps`).
- **Additional Page & BFF Headers:** `X-Content-Type-Options: nosniff`, `Referrer-Policy: strict-origin-when-cross-origin`, `Permissions-Policy: camera=(), microphone=(), geolocation=(), payment=(), usb=()`, `X-Frame-Options: DENY`, `Cross-Origin-Resource-Policy: same-origin`, `Cross-Origin-Opener-Policy: same-origin` (on trustworthy HTTPS origins), `Cache-Control: no-store, private, max-age=0`, `Pragma: no-cache`, `Vary: Host, Cookie`, `X-Robots-Tag: noindex, nofollow`. All `/api/*` BFF responses also carry `"Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'"`.
- **Dynamic 404 Nonce Support:** `src/app/[...slug]/page.tsx` runs dynamically (`await headers(); notFound();`) so unmatched URLs render neutral `UnavailableStoreView` with a valid per-request nonce (`0` CSP violations verified in Chromium).

### 3. Golden Journeys (`A–L`) & Isolation Matrix Verification

Executed live verification script `verify-8a6-closure.mjs` against packaged Spring Boot `V061` JAR (`18080`), persistent Compose PostgreSQL/Redis, two concurrent production Next.js instances (`3106` & `3107`), toggleable TCP outage proxy (`18089 -> 3108`), and headless Playwright Chromium:

- **Journey A (Published Anonymous Storefront):** `kitroom.commerceos.local:3106` rendered HTTP `200`, `Guest` header state, header/nav/main/footer landmarks, and `0` CSP violations.
- **Journey B (Authenticated SSR Zero Flash):** Real login for `qa.8a4.shopper@kitroom.example` issued `Path=/; HttpOnly; SameSite=Lax`; Chromium verified initial `domcontentloaded` header HTML rendered `Asha QA` without flashing `Guest`.
- **Journey C (Session Expiry & Logout Revocation):** Clicking `Sign out` triggered BFF CSRF + `POST /api/v1/auth/logout` (`204`), cleared session cookies, and replaying the prior `cos_shopper` cookie against Instance B returned `Session expired` without authenticating.
- **Journey D & K (Mobile Navigation & Accessibility Smoke):** Verified `320px` width (`scrollWidth: 320 === clientWidth: 320`), `44x44+` mobile menu button touch target, `0` unnamed buttons/links, skip-to-content link, `reducedMotion: "reduce"`, and `Escape` closing the mobile drawer with focus restored to `Open navigation menu`.
- **Journey E & F (Multi-Tenant Branding, Unknown & Unpublished Domains):** `loomcraft.commerceos.local` rendered Loomcraft independently; `unknown.commerceos.local` returned `404` without Kitroom/Loomcraft disclosure; `/dev/ui-preview` returned `404` in production.
- **Journey G & H (Cross-Tenant Auth Isolation, Proxy & CSRF Defense):** Kitroom `cos_shopper` replayed on Loomcraft returned `authenticated: false` on `/api/v1/auth/session` and `Guest` Loomcraft HTML on `/` without `Asha QA`; spoofed `X-Internal-Tenant-*` and `X-Forwarded-Host` left Loomcraft unchanged; `X-Tenant-Id` override returned `404` SSR / `403` BFF; forged and expired backend HMAC signatures returned `403`; blocked `/api/v1/{merchant/orders,platform/tenants,auth/register,account/profile,cart,checkout/orders}`, `/actuator/health`, traversal `/api/v1/storefront/%2e%2e/merchant/orders`, `POST /api/v1/storefront/config`, missing CSRF `login`, and cross-origin `Origin: https://evil.example` `login` all failed closed; 20 simultaneous interleaved requests across instances `3106` & `3107` exhibited `0` cross-tenant/cross-shopper leakage (**Journey L**).
- **Journey I (Backend Outage & Recovery):** Disabling TCP proxy caused SSR `Storefront temporarily unavailable` (without exposing backend port `18089` or secrets) and BFF `502/503`; re-enabling proxy restored `Kitroom Apparel` HTTP `200`.
- **Journey J (Production CSP & Bundle Secret Scan):** Rotating request nonces confirmed; injecting `<button onclick="...">` and `<img onerror="...">` was actively blocked with `script-src` CSP violation events; `17` static files under `.next/static` scanned with `0` leaked `.env` secrets, HMAC keys, or backend origins.

### 4. Consolidated Acceptance Matrix

| Acceptance requirement | Required status | Verified Evidence |
|---|---|---|
| Next.js application boots | PASS | `pnpm --filter @commerceos/storefront build` + production `next start` (`3106`/`3107`) HTTP `200` |
| Shared package integration | PASS | `@commerceos/ui`, `@commerceos/api-client`, `@commerceos/validation` integrated; `74/74` Vitest & `6/6` builds pass |
| Shared design system | PASS | `packages/ui/src/styles/tokens.css` (`@theme inline`), `storefrontTheme.ts`, `design-system.test.tsx` (`3/3`), `ui.test.tsx` (`5/5`) |
| Request-scoped tenant resolution | PASS | `host-resolution.ts` + `bootstrap.ts`; concurrent `20`-request burst across `3106`/`3107` (`0` leaks) |
| Signed backend host resolution | PASS | `hmac.ts` (`hmac-signing.test.ts` `4/4`) + Spring Boot `V061` live verification; forged/expired sigs rejected `403` |
| Restricted BFF authorization | PASS | `proxy-policy.ts` + `bff-proxy.test` (`6/6`) + live blocked checks (`/merchant/*`, `/platform/*`, `/cart`, `/checkout`, traversal) |
| SSR authentication cookies | PASS | `cookies.ts` (`auth-session.test.ts` `8/8`) enforcing `Path=/`, `HttpOnly`, `SameSite=Lax`, no `Domain=` |
| Secure cookie propagation | PASS | Live `POST /api/v1/auth/login` + `logout` `Set-Cookie` multi-header forwarding (`getSetCookie()`) verified |
| SSR authenticated shopper detection | PASS | `session-resolver.ts` SSR `Asha QA` verified live (`curl`/HTTP + Playwright) |
| No authentication hydration flash | PASS | `hydration-session.test.tsx` (`2/2`) + Playwright initial DOM `domcontentloaded` check (`Guest` absent) |
| CSRF enforcement | PASS | `csrf.ts` + live `GET /auth/csrf` -> bad-CSRF `403`, wrong-Origin `403`, valid login `200` & logout `204` |
| Typed API error normalization | PASS | `errors.ts` (`errors.test.ts` `3/3`) + live `429 RATE_LIMIT_EXCEEDED` normalization |
| Responsive header | PASS | `StorefrontHeader.tsx`, `navigation-layout.test.tsx` (`5/5`), Playwright desktop/mobile captures |
| Mobile navigation | PASS | `MobileNavigation.tsx` (`44x44` trigger, `Drawer` Escape focus restoration verified live) |
| Responsive footer | PASS | `StorefrontFooter.tsx`, `8a5-footer-mobile.png`, verified without fake support/policy claims |
| Tenant branding isolation | PASS | Kitroom vs Loomcraft CSS vars & nav isolated cleanly (`8a5-kitroom-*` vs `8a5-loomcraft-*`) |
| Unknown storefront neutral handling | PASS | `unknown.commerceos.local` HTTP `404` neutral `UnavailableStoreView` (`0` merchant disclosure) |
| Unpublished storefront neutral handling | PASS | `bff-security.test.ts` & `bootstrap` map `403`/`404` `TENANCY_NOT_RESOLVED` to neutral `UnavailableStoreView` |
| Backend outage handling | PASS | Toggleable proxy outage verified safe SSR `Storefront temporarily unavailable` + BFF recovery |
| Cross-tenant shopper isolation | PASS | Kitroom session replayed on Loomcraft returned `authenticated: false` and `Guest` Loomcraft shell |
| Concurrent request isolation | PASS | `Promise.all` `20`-request concurrent multi-instance burst (`3106`/`3107`) passed with zero contamination |
| Production CSP enforcement | PASS | `proxy.ts` + `csp.ts` (`csp-security.test.tsx` `4/4`) + live `0` CSP violations on `/` & `/[...slug]` + active XSS block |
| Security headers | PASS | `nosniff`, `DENY`, `Referrer-Policy`, `Permissions-Policy`, `CORP`, HTTPS `COOP`+`HSTS`, API `default-src 'none'` verified |
| No-store caching | PASS | `Cache-Control: no-store, private, max-age=0`, `Pragma: no-cache`, `Vary: Host, Cookie`, `force-dynamic` SSR |
| Client bundle secret protection | PASS | `config-boundary.test.ts` (`7/7`) + `17` `.next/static` production files scanned (`0` secret leaks) |
| Accessibility shell checks | PASS | Playwright `a11ySmokePassed` (`0` unnamed controls, skip link, `44x44+`, Escape focus restore, reduced motion, `320px` `0px` overflow) |
| Responsive layouts | PASS | Verified `0px` horizontal overflow (`scrollWidth <= clientWidth`) at `320`, `360`, `390`, `768`, `1024`, `1440` |
| Production build | PASS | `pnpm build` succeeded across all `6` workspace projects (`_not-found`, `/`, `/[...slug]`, `/api/[...path]`, `/dev/ui-preview`, `ƒ Proxy`) |
| OpenAPI synchronization | PASS | `pnpm openapi:check` passed (`OpenApiContractSyncTest` `1/1`, `@hey-api/openapi-ts` zero drift) |
| Database preservation | PASS | PostgreSQL unchanged (`flyway: 61`, `V061`, `0` failed, `80` `FORCE RLS` tables, backups `1,001,642` & `537,525` bytes intact) |
| Remote CI | PASS (8A.1–8A.5); 8A.6 Closure Running | Verified `5/5` on `50255921851` (8A.1), `50259714216` (8A.2), `50265010465` (8A.3), `50273542453` (8A.4), `50279037843` (8A.5); 8A.6 CI run verified post-push |

### 5. Final Consolidated Verification & Preservation Summary

- **Vitest Workspace (`74/74` across `16` test files / `6` projects):** `@commerceos/storefront` `52/52` (`11` files), `@commerceos/ui` `5/5` (`1` file), `@commerceos/api-client` `7/7` (`1` file), `@commerceos/validation` `7/7` (`1` file), `@commerceos/merchant-dashboard` `2/2` (`1` file), `@commerceos/platform-admin` `1/1` (`1` file).
- **Workspace Gates:** `pnpm peers check` clean, `pnpm openapi:check` passed, `pnpm format:check` clean, `pnpm lint` clean, `pnpm typecheck` (`6/6`), `pnpm build` (`6/6`), `pnpm audit --audit-level=high` exit `0` (`1` low + `1` moderate transitive dev/tooling advisories), `git diff --check` clean.
- **Database & Backend Preservation:** Zero backend Java production files or Flyway migrations modified (`V061`, `61` migrations, `80` `FORCE RLS` tables preserved; backups `commerceos-pre-7d6-v055-20261216.sql` [`1,001,642` bytes] and `commerceos-pre-7e6-v059-20261217.sql` [`537,525` bytes] preserved; Milestone II backend baseline `684/684` across `126` suites unchanged + validated by `OpenApiContractSyncTest` and remote CI).
- **Commits & CI Runs:** `8A.1` `a23552d` (`50255921851` `5/5`), `8A.2` `c6cc883` (`50259714216` `5/5`), `8A.3` `6db93c9` (`50265010465` `5/5`), `8A.4` `5c4eadb` (`50273542453` `5/5`), `8A.5` `91122da` (`50279037843` `5/5`), `8A.6` closure commit pushed below.
- **Known Limitations, Deferred Work & External Gates:** Shopper storefront home/collection/policy pages remain deferred to Phase `8B`; catalog/search to `8C`; PDP/customizer to `8D`; cart/checkout to `8E`; shopper login/registration/account/tracking UI to `8F`; full storefront-wide WCAG 2.2 AA certification to `8G` (automated accessibility smoke checks verified shell controls only). Open external/governance gates retained unchanged: `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, non-blocking low/moderate audit advisories. **Explicit confirmation: Phase `8B` has NOT started.**
