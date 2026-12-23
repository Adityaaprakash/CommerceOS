# Phase 9A Closure Report — Merchant Dashboard Shell, Auth, Workspace Isolation, RBAC, MFA & Step-Up (`9A.1`–`9A.6`)

- **Overall Status:** **PHASE 9A COMPLETE & CI-VERIFIED (`30/30` jobs passed)** (`9A.1`–`9A.6` all pushed and remote CI `5/5` passed).
- **Starting Baseline:** Phase 8 closure commit **`9120c24`** (`9120c248e6d3228a70ba5f4a3ac0a159912ae535`), remote CI **`51298723818`** (`5/5` Passed).
- **Schema & Persistent Data:** **`NOT APPLICABLE — SCHEMA UNCHANGED`** (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables, `app_runtime` `rolsuper=false`/`rolbypassrls=false`, `tenants=2`, `published_products=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchant_users=0`, `memberships=0`).
- **Backend Java Changes:** **Zero** — entire Phase 9A reused existing backend identity, tenancy, RBAC, MFA, and catalog/settings controllers unchanged.
- **New Dependencies Added:** `qrcode` + `@types/qrcode` in `apps/merchant-dashboard` (`9A.5`, offline local PNG data-URL QR rendering; zero third-party network requests, `0` peer issues, `0` new high/critical advisories).

---

## 1. Checkpoint Matrix (`9A.1`–`9A.6`)

| Checkpoint | Commit | Remote CI Run | Result | Key Evidence |
|---|---|---|---|---|
| **9A.1** — Vite foundation, env validator, generated-DTO API client & QueryClient | `3a1227e` (`3a1227e360cc0dd1caf7e03e181df3d96630409d`) | [`51311413403`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51311413403) | **5/5 Passed** (Hygiene `0m10s`, OpenAPI `1m17s`, Frontend `2m18s`, Backend `12m42s`, SCA/SBOM/Trivy `3m15s`) | `LIVE_9A1_FOUNDATION_OK` (`9a1-foundation-verification.json`) |
| **9A.2** — Design system, responsive shell, collapsible rail, mobile drawer & operational UI | `cbaff68` (`cbaff684c9de6871c5745a1db0aca4457406a97a`) | [`51316939834`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51316939834) | **5/5 Passed** (Hygiene `0m9s`, OpenAPI `1m22s`, Frontend `2m58s`, Backend `13m41s`, SCA/SBOM/Trivy `3m58s`) | `LIVE_9A2_SHELL_OK` (`9a2-shell-verification.json`, `8/8` viewports, `5/5` axe `0`, `text-on-accent` contrast fix) |
| **9A.3** — Merchant auth state machine, in-memory CSRF, epoch fencing & route guards | `425397c` (`425397caf2bca8839c7521c1b04ae333e32bea43`) | [`51322573108`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51322573108) | **5/5 Passed** (Hygiene `15s`, OpenAPI `1m29s`, Frontend `1m51s`, Backend `17m45s`, SCA/SBOM/Trivy `3m40s`) | `LIVE_9A3_AUTHENTICATION_OK` (`9a3-authentication-verification.json`, `15/15` checks, `2/2` axe `0`) |
| **9A.4** — Multi-tenant workspace switching, controlled `X-Tenant-Id` & cache purification | `d1d73b5` (`d1d73b56c8943300c2cee29dcdfceb390dcc8a37`) | [`51337623463`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51337623463) | **5/5 Passed** (Hygiene `8s`, OpenAPI `1m16s`, Frontend `2m22s`, Backend `18m38s`, SCA/SBOM/Trivy `3m28s`) | `LIVE_9A4_WORKSPACE_ISOLATION_OK` (`9a4-workspace-isolation-verification.json`, Kitroom `7` vs Loomcraft `5` `0` overlap, `403 MEMBERSHIP_REQUIRED`, mobile top-bar polish) |
| **9A.5** — Effective permissions, route/action guards, offline MFA wizard & step-up coordinator | `d08359b` (`d08359bab6e1e3b57f5d054ddd2bf8ab4e0c7aff`) | [`51344863904`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51344863904) | **5/5 Passed** (Hygiene `10s`, OpenAPI `1m44s`, Frontend `2m22s`, Backend `16m47s`, SCA/SBOM/Trivy `3m50s`) | `LIVE_9A5_RBAC_MFA_OK` (`9a5-rbac-mfa-verification.json`, `12/12` checks, `3/3` axe `0`, real offline QR + TOTP + step-up + role filtering) |
| **9A.6** — Consolidated integration, dead-code cleanup, final security/a11y sweep & closure | `ca308c1` (`ca308c1ea771755031acc9276f0250a54e852915`) | [`51350378127`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/51350378127) | **5/5 Passed** (Hygiene `11s`, OpenAPI `1m13s`, Frontend `2m27s`, Backend `17m56s`, SCA/SBOM/Trivy `3m56s`) | `LIVE_9A6_FOUNDATION_CLOSURE_OK` (`9a6-closure-verification.json`, `9/9` axe `0`, `8/8` viewports `0` overflow, dead `MfaEnrollGatePage` removed, `291/291` Vitest, `6/6` builds) |

---

## 2. Final Architecture & Integration Guide for Phase 9B–9G Modules

Future merchant dashboard modules MUST reuse this single provider hierarchy (`AppProviders.tsx`) without creating duplicate providers or API clients:

```text
AppErrorBoundary
  └─ MerchantRuntimeContext (apiClient, csrfManager, subscribeApiError, setActiveTenantId)
       └─ QueryClientProvider (createMerchantQueryClient — retry<=2 transient reads, 0 mutation retry)
            └─ MerchantAuthProvider (session cookie + single-flight GET /auth/session, authEpoch, in-memory CSRF)
                 └─ WorkspaceProvider (GET /auth/workspaces, activeWorkspace, workspaceEpoch, cache purge)
                      └─ StepUpProvider (POST /auth/mfa/step-up, derived activePending auto-cancel)
                           └─ AppRouter
```

1. **API Calls:** Use `useMerchantRuntime().apiClient` (`createMerchantApiClient` wrapping `@commerceos/api-client` generated DTOs). Requests under `/merchant/**` (except `/merchant/staff/invitations/accept`) automatically attach `X-Tenant-Id` from the active workspace store and reject locally if no workspace is active. Arbitrary `tenantIdOverride` is removed. `/auth/**` stays tenant-independent.
2. **Query Keys:** Place every tenant-scoped query under `merchantQueryKeys.tenant(activeTenantId).*`. On workspace switch, `WorkspaceProvider` cancels and removes `["merchant", "tenant"]` and clears settled/pending mutation cache automatically. Never persist query caches in Web Storage.
3. **Request & Mutation Fencing:** Capture `const scope = workspace.captureRequestScope()` before submitting mutations/reads and confirm `workspace.isScopeCurrent(scope)` before updating local UI state.
4. **Permissions:** Wrap routes in `<RequireRoutePermission routeId="..." />` and action controls in `<PermissionGate anyOf={[...]} mode="hide" | "disable" />` (backed strictly by backend `activeWorkspace.effectivePermissions`; backend enforces independently). Note `analytics` requires `FINANCE_EXPORT`, `shipping` requires `INTEGRATIONS_MANAGE | INVENTORY_MANAGE`, `staff` is `ownerOnly` (`STAFF_ADMIN`).
5. **Step-Up Elevation:** Call `const outcome = await useStepUp().requestStepUp({ reason, requiredPermission })` before invoking step-up-gated endpoints (`INTEGRATIONS_MANAGE` updates, `FINANCE_EXPORT` exports, `REFUND_INITIATE`, `STAFF_ADMIN`, recovery-code regen). Check `outcome.ok === true` and re-confirm scope before submitting; never auto-replay failed mutations.
6. **UI Primitives:** Reuse `PageHeader`, `SurfaceCard`, `DataTableContainer` (`components/tables/DataTable.tsx`), `MoneyCell`, `QuantityCell`, `ConfirmDialog`, and `@commerceos/ui` controls.

---

## 3. Consolidated Acceptance Matrix (`A01`–`A132`) & Golden Journeys (`A`–`L`)

| Range / Journey | Status | Evidence Source |
|---|---|---|
| **A01–A16** (Foundation) | **PASS** | `foundation-9a1.test.tsx` + `9a1-foundation-verification.json` (`LIVE_9A1_FOUNDATION_OK`) |
| **A17–A36** (Application shell) | **PASS** | `shell-9a2.test.tsx` + `9a2-shell-verification.json` (`LIVE_9A2_SHELL_OK`, `8/8` viewports, `5/5` axe `0`, `text-on-accent` contrast fix) |
| **A37–A64** (Auth, CSRF & guards) | **PASS** *(no refresh endpoint exists; opaque cookie + `/auth/session` revalidation)* | `auth-9a3.test.tsx` + `9a3-authentication-verification.json` (`LIVE_9A3_AUTHENTICATION_OK`, `15/15` checks) |
| **A65–A88** (Workspace isolation) | **PASS** *(in-memory selection hint — `0` Web Storage entries)* | `workspace-9a4.test.tsx` + `9a4-workspace-isolation-verification.json` (`LIVE_9A4_WORKSPACE_ISOLATION_OK`, Kitroom `7` vs Loomcraft `5`, `0` overlap) |
| **A89–A120** (Permissions, MFA & step-up) | **PASS** *(session-bound 10m backend step-up freshness)* | `rbac-mfa-9a5.test.tsx` + `9a5-rbac-mfa-verification.json` (`LIVE_9A5_RBAC_MFA_OK`, `12/12` checks) |
| **Golden Journeys A–L** | **PASS** | Covered sequentially across `verify-9a1.mjs`–`verify-9a5.mjs` + consolidated `verify-9a6.mjs` (`LIVE_9A6_FOUNDATION_CLOSURE_OK`) |
| **A121–A132** (Integration, security, a11y, build, DB & closure) | **PASS** | `291/291` Vitest (`64` files), `6/6` builds, `9/9` axe `0`, `8/8` viewports `0` overflow, `dist` secret scan clean, persistent PG & backups untouched |

---

## 4. Final Verification Totals (9A.6)

- **Workspace Vitest:** **`291/291`** across **`64`** test files (`api-client 8`, `validation 7`, `ui 5`, `platform-admin 1`, `merchant-dashboard 33` across `6` files, `storefront 237` across `54` files).
- **Quality Gates:** `prettier --check`, `pnpm -r peers check`, `pnpm typecheck` (`6/6`), `eslint .` (`0` errors / `0` warnings), `pnpm build` (`6/6`), `pnpm audit --audit-level=high` (`1 low | 1 moderate`), `git diff --check`.
- **Production Bundle Sizes:** `apps/merchant-dashboard` `dist/assets/index-ClnSf2qV.js` **`573.03 kB`** (`176.13 kB` gzip; `573,038` B), `dist/assets/index-Dy2idloQ.css` **`33.31 kB`** (`7.19 kB` gzip); `apps/platform-admin` `393.61 kB` JS (`122.48 kB` gzip) / `23.94 kB` CSS (`5.67 kB` gzip). *(Non-blocking Vite `>500 kB` chunk warning documented for route-level lazy splitting as Phase `9B–9G` modules expand.)*
- **Backend Regression Evidence:** Zero backend Java, security-config, or Flyway changes in Phase 9A; remote CI `Backend Quality & PostgreSQL Tests` passed on every checkpoint (`51311413403`, `51316939834`, `51322573108`, `51337623463`, `51344863904` [`16m47s`], building on verified `689/689` across `128` Surefire suites).
- **OpenAPI Drift:** Zero contract changes; verified remotely in CI `OpenAPI Contract & Client Drift` on every push.
- **Persistent DB & Backups:** `V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables, `app_runtime` & `migration_owner` non-super/non-BYPASSRLS, `tenants=2`, `publishedProducts=9`, `orders=0`, `carts=31`, `shoppers=4`, `merchantUsers=0`, `memberships=0`. Backups untouched: `commerceos-pre-7d6-v055-20261216.sql` (`1,001,642` B) & `commerceos-pre-7e6-v059-20261217.sql` (`537,525` B). Disposable containers cleaned up.

---

## 5. Honest Limitations & Preserved External / Governance Gates

- **Backend Contract Limitations:** No explicit refresh-token endpoint exists (opaque PostgreSQL-backed `HttpOnly` cookies + single-flight `GET /api/v1/auth/session` revalidation); `GET /api/v1/auth/workspaces` omits `tenantStatus` (suspended state detected from runtime `TENANT_SUSPENDED` error responses); backend step-up freshness (`mfa_verified_at`, 10m merchant window) is session-bound rather than tenant/operation-bound (frontend compensates by canceling pending challenges on workspace switch/logout/permission revoke); merchant self-registration UI is intentionally omitted.
- **Manual Screen-Reader & Automated A11y Scope:** Automated `@axe-core/playwright` (`9/9` states `0` violations) does not substitute for manual WCAG certification. `G80 MANUAL_NVDA_PENDING` remains open.
- **Preserved Open Gates:** `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP statutory reviews, production cloud/KMS/S3/email infrastructure, `1 low | 1 moderate` transitive npm advisories, real-user field Core Web Vitals, third-party Razorpay iframe accessibility, and guest lost-response recovery requiring a known `orderNumber`.

---

## 6. Visual Evidence Index (`docs/evidence/phase-9a/`)

- **9A.2:** `9a2-shell-desktop.png`, `9a2-navigation-collapsed.png`, `9a2-shell-mobile.png`, `9a2-navigation-drawer.png`
- **9A.3:** `9a3-login-desktop.png`, `9a3-login-mobile.png`, `9a3-validation-state.png`, `9a3-authenticated-shell.png`
- **9A.4:** `9a4-workspace-switcher-desktop.png`, `9a4-workspace-switcher-mobile.png`, `9a4-kitroom-workspace.png`, `9a4-loomcraft-workspace.png`
- **9A.5 (sanitized — zero secrets, QR codes, or recovery codes):** `9a5-mfa-enrollment-sanitized.png`, `9a5-owner-navigation.png`, `9a5-fulfilment-navigation.png`, `9a5-finance-navigation.png`, `9a5-access-denied.png`
- **9A.6:** `9a6-final-dashboard-desktop.png`, `9a6-final-dashboard-mobile.png`
