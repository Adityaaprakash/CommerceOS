# Phase 9A Report — Merchant Dashboard Shell, Foundation & Authentication (`9A.1`–`9A.3`)

- **Overall Status:** **`9A.1`** Complete & Remote CI Passed (`3a1227e` / `51311413403`, `5/5`); **`9A.2`** Implemented & Locally Verified (`LIVE_9A2_SHELL_OK`, pending commit/push/CI); **`9A.3`**–**`9A.6`** not started.
- **Starting Baseline:** Phase 8 closure commit **`9120c24`** (`9120c248e6d3228a70ba5f4a3ac0a159912ae535`), remote CI **`51298723818`** (`5/5` Passed).
- **Schema & Persistent Data:** **`NOT APPLICABLE — SCHEMA UNCHANGED`** (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables, `tenants=2`, `published_products=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchant_users=0`, `memberships=0`).
- **New Dependencies Added:** **Zero** — reused existing installed `react@19.3.1`, `react-router@8.5.3`, `@tanstack/react-query@5.108.4`, `lucide-react@1.83.0`, `tailwindcss@4.3.5`, `zod@4.6.7`, `react-hook-form@7.92.0`, `zustand@5.1.0`, `recharts@3.11.2`, `@commerceos/api-client`, `@commerceos/ui`, `@commerceos/validation`.

---

## 1. Checkpoint Matrix (`9A.1`–`9A.3`)

| Checkpoint | Implementation | Local Verification | Live Evidence | Commit | Remote CI | Status |
|---|---|---|---|---|---|---|
| **9A.1** | Dev `/api` proxy (`vite.config.ts`), `.env.example`, strict env validator (`lib/config/env.ts`), RFC 9457 error normalization (`lib/api/errors.ts`), generated-DTO merchant client (`lib/api/merchant-client.ts`), tenant-isolated `QueryClient` + keys (`lib/query/*`), `AppErrorBoundary` + `FoundationStates`, `AppProviders`, route map & `AppRouter`, `foundation-9a1.test.tsx`, `e2e/verify-9a1.mjs` | `format:check`, `peers`, `typecheck` `6/6`, `lint` `0`/`0`, Vitest **`265/265`** across **`60`** files (`merchant-dashboard` `7/7` across `2` files), `build` `6/6` (`342.08 kB` JS / `108.38 kB` gzip), `audit --audit-level=high` (`1 low \| 1 moderate`) | **`LIVE_9A1_FOUNDATION_OK`** (`docs/evidence/phase-9a/9a1-foundation-verification.json`, real Spring Boot `GET /api/v1/auth/session` + `/auth/csrf` returning `MERCHANT`, `0` storage tokens, `0` secret leaks, `0` console errors, persistent PG untouched) | **`3a1227e`** (`3a1227e360cc0dd1caf7e03e181df3d96630409d`) | **`51311413403`** (`5/5` Passed) | **Complete** |
| **9A.2** | Operational layout tokens (`src/index.css`), `nav-config.ts` (`MERCHANT_ROUTE_ICONS`, nested route matching, RBAC predicate hook), `MerchantSidebar` (collapsible `15.5rem` ↔ `4.5rem`, floating unclipped tooltips), `ProfileMenu` (keyboard nav, Escape focus restore, truncation), `MerchantTopBar` (mobile menu trigger, route label, workspace context chip, zero fake notifications), `MerchantShell` (skip link, desktop sticky rail, mobile `Drawer`), `PagePrimitives`, `DataTable` (`MoneyCell`/`QuantityCell`/loading/empty/pagination), `ConfirmDialog`, polished `OverviewPage` & `PlaceholderModulePage` (zero fabricated KPIs), `src/__tests__/setup.ts` (`afterEach(cleanup)`), `shell-9a2.test.tsx`, `e2e/verify-9a2.mjs` | `format:check`, `peers`, `typecheck` `6/6`, `lint` `0`/`0`, Vitest **`270/270`** across **`61`** files (`merchant-dashboard` **`12/12`** across `3` files), `build` `6/6` (`merchant-dashboard` `365.03 kB` JS / `114.53 kB` gzip; `30.60 kB` CSS / `6.75 kB` gzip), `audit --audit-level=high` (`1 low \| 1 moderate`), `git diff --check` | **`LIVE_9A2_SHELL_OK`** (`docs/evidence/phase-9a/9a2-shell-verification.json`, `8/8` viewports `320..1920` zero overflow, `5/5` `@axe-core/playwright` states `0` critical/`0` serious/`0` moderate/`0` minor, Escape focus restore verified, reduced-motion `1e-05s`, `0` storage tokens, `0` console errors; 4 screenshots visually inspected — caught & fixed `text-accent-ink` -> `text-on-accent` contrast defect on brand badge & skip link) | Pending Commit | Pending Push | Locally Verified |
| **9A.3** | Not started | — | — | — | — | Pending |

---

## 2. Backend Contract Audit Summary (`AuthController` / `WorkspaceController` / `IdentityAuthFilter`)

- **Session Model:** Opaque PostgreSQL-backed HttpOnly cookies (`__Host-cos_merchant` in secure TLS mode, `cos_merchant` in local HTTP dev), `Path=/`, `SameSite=Lax`. **No explicit refresh-token endpoint exists** in `AuthController.java`; `GET /api/v1/auth/session` returns authoritative `idleExpiresAt` (`30m` merchant) and `absoluteExpiresAt` (`12h` merchant), `authState` (`AUTHENTICATED` | `MFA_ENROLL_REQUIRED` | `MFA_CHALLENGE`), `mfaEnabled`, `mfaVerifiedAt`, `stepUpExpiresAt`, and session-bound `csrfToken`.
- **CSRF Model:** `GET /api/v1/auth/csrf` returns `{ csrfToken, headerName: "X-CSRF-Token", audience: "MERCHANT" }` and sets HttpOnly pre-auth cookie `cos_merchant_csrf` (`__Host-cos_merchant_csrf` in TLS). Required on all non-safe mutations including `/login`, `/logout`, `/verify-email`, `/verify-email/resend`, `/password/reset-request`, `/password/reset`, and `/mfa/**`.
- **Password Policy (`PasswordService.java`):** `MERCHANT` and `PLATFORM` privileged minimum length is **`12..128`** characters (versus `8..128` for `SHOPPER`).
- **Email Action Links (`AuthService.java`):** Verification links target `/auth/verify-email`; password reset links target `/auth/password/reset` (both `/auth/reset-password` and `/auth/password/reset` routes wired).
- **Audience & Workspace Isolation:** `SessionCookieCodec.java` rejects cross-audience cookies with `AUDIENCE_MISMATCH` (`403`). `GET /api/v1/auth/workspaces` requires `ROLE_MERCHANT` (`Cache-Control: no-store`). `/api/v1/merchant/**` requires `X-Tenant-Id` validated by `MerchantWorkspaceFilter.java`.
- **CORS (`IdentitySecurityConfigurer.java`):** `allowCredentials: true`, allows `http://localhost:5173` in local profile, exposes `ETag`, allows `Content-Type`, `X-CSRF-Token`, `X-Correlation-Id`, `X-Request-Id`, `X-Tenant-Id`, `If-Match`, `Idempotency-Key`.

---

## 3. Checkpoint 9A.1 Acceptance Matrix (`A01`–`A16`)

| ID | Result | Evidence |
|---|---|---|
| A01–A04 | PASS | Existing `apps/merchant-dashboard` preserved; Vite dev proxy & `pnpm build` `6/6` + shared `@commerceos/{ui,api-client,validation}` resolved |
| A05–A06 | PASS | `createMerchantApiClient` wraps generated DTOs; `AppProviders` composes `AppErrorBoundary`, `MerchantRuntimeContext`, `QueryClientProvider` |
| A07–A09 | PASS | Public auth entries, module placeholders (zero fabricated metrics), `/access-denied`, `*` not-found, and `AppErrorBoundary` verified via Vitest + live SPA proxy |
| A10–A11 | PASS | `loadMerchantRuntimeConfig` rejects prod HTTP/localhost & secret-like `VITE_*` vars; `dist/assets/*.js` scanned clean |
| A12–A14 | PASS | `AbortSignal` propagation + timeout abort tested; `shouldRetryMerchantQuery` retries only transient reads (`max 2`, never `401/403/422/429`/mutations); `merchantQueryKeys.tenant(id).*` isolates cache |
| A15–A16 | PASS | Zero shopper cookies/BFF ported from `apps/storefront`; zero backend duplication; live `GET /api/v1/auth/session` & `/auth/csrf` returned `audience: "MERCHANT"` |

---

## 4. Open External & Governance Gates (Preserved Unchanged)

`G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP statutory reviews, production cloud/KMS/S3/email infra, `1 low | 1 moderate` transitive npm advisories, real-user field Core Web Vitals, third-party Razorpay iframe accessibility, and guest lost-response recovery requiring a known `orderNumber`.
