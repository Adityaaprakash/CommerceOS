# Phase 8A Incremental Report

| Checkpoint | Implementation | Tests | Git | CI | Status |
|---|---|---|---|---|---|
| 8A.1 | Complete | Passed (`3` files / `16/16` `@commerceos/storefront` Vitest tests; `34/34` workspace Vitest tests across `6` projects; `next typegen && tsc --noEmit`, `next build`, `eslint .`, `prettier --check .`, zero server-only symbols in `.next/static`) | Pushed (`a23552d`) | Passed (`5/5` CI `50255921851`) | Closed |
| 8A.2 | Complete | Passed (`5/5` `@commerceos/ui` + `19/19` `@commerceos/storefront` = `41/41` workspace Vitest across `6` projects; `pnpm typecheck`, `pnpm lint`, `pnpm build`, `pnpm format:check`; Playwright Chromium verified `0` horizontal overflow at `320px`/`360px`/`768px`/`1440px`, Dialog/Drawer Escape & focus restoration, `@theme inline` per-tenant CSS variable scoping, and `/dev/ui-preview` production `404` fail-closed) | Pending | Pending | Ready to Commit |
| 8A.3 | Pending | | | | |
| 8A.4 | Deferred | | | | |
| 8A.5 | Deferred | | | | |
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
