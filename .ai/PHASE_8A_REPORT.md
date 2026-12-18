# Phase 8A Incremental Report

| Checkpoint | Implementation | Tests | Git | CI | Status |
|---|---|---|---|---|---|
| 8A.1 | Complete | Passed (`3` files / `16/16` `@commerceos/storefront` Vitest tests; `34/34` workspace Vitest tests across `6` projects; `next typegen && tsc --noEmit`, `next build`, `eslint .`, `prettier --check .`, zero server-only symbols in `.next/static`) | Pushed (`a23552d`) | Passed (`5/5` CI `50255921851`) | Closed |
| 8A.2 | Complete | Passed (`5/5` `@commerceos/ui` + `19/19` `@commerceos/storefront` = `41/41` workspace Vitest across `6` projects; `pnpm typecheck`, `pnpm lint`, `pnpm build`, `pnpm format:check`; Playwright Chromium verified `0` horizontal overflow at `320px`/`360px`/`768px`/`1440px`, Dialog/Drawer Escape & focus restoration, `@theme inline` per-tenant CSS variable scoping, and `/dev/ui-preview` production `404` fail-closed) | Pushed (`c6cc883`) | Passed (`5/5` CI `50259714216`) | Closed |
| 8A.3 | Complete | Passed (`6` files / `30/30` `@commerceos/storefront` Vitest tests; `52/52` workspace Vitest tests across `6` projects; live Spring Boot `V061` + PostgreSQL/Redis/MinIO + Next.js BFF verified `kitroom.commerceos.local` `200`, `loomcraft.commerceos.local` `200`, spoofed `X-Internal-Tenant-Host` stripped, `unknown.commerceos.local` `404`, `/api/v1/merchant/orders` `403`, `POST` `405`, forged backend signature `403`, `Cache-Control: no-store, private, max-age=0`; Playwright `8a3-*.png` verified) | Pushed (`6db93c9`) | Passed (`5/5` CI `50265010465`) | Closed |
| 8A.4 | Complete | Passed (`9` files / `43/43` `@commerceos/storefront` Vitest tests; `65/65` workspace Vitest tests across `6` projects; `pnpm typecheck`, `pnpm lint`, `pnpm build`, `pnpm format:check`; live Spring Boot `V061` + PostgreSQL + Next.js verified `GET /api/v1/auth/csrf` `200`, invalid/cross-origin CSRF `403`, `POST /api/v1/auth/login` `200` with `Path=/; HttpOnly; SameSite=Lax`, authenticated SSR HTML zero-flash & zero-token-leakage, Playwright hydration parity, Kitroom-on-Loomcraft cross-tenant session isolation `authenticated=false`, and `POST /api/v1/auth/logout` `204` revocation) | Pushed (`5c4eadb`) | Passed (`5/5` CI `50273542453`) | Closed |
| 8A.5 | Complete | Passed (`10` files / `48/48` `@commerceos/storefront` Vitest tests; `70/70` workspace Vitest tests across `6` projects; `pnpm typecheck`, `pnpm lint`, `pnpm build`, `pnpm format:check`; live Spring Boot `V061` + Next.js production server + Playwright Chromium verified Kitroom & Loomcraft responsive header/mobile drawer/footer, `0px` horizontal overflow at `320px/360px/390px/768px/1024px/1440px`, Escape focus restoration, authenticated `Asha QA` + `Sign out`, and `8` screenshots under `docs/evidence/phase-8a/8a5-*.png`) | Pending | Pending | Ready to Commit |
| 8A.6 | Deferred | | | | |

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
- **Next Unfinished Requirement:** Commit, push, and verify remote CI for `8A.5`, then execute `8A.6` (strict production CSP, security headers, multi-instance & tenant isolation verification, bundle/secret inspection, and Phase `8A` closure).
