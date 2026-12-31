# CommerceOS — Phase 10B Report (Theme Draft, Signed Preview, Publish & Rollback)

Last updated: `2026-12-30` | Scope: **Phase `10B.1`–`10B.6` Complete** (persistent Compose PostgreSQL upgraded **`V063 -> V064`**, `64/64` successful, `0` failed, `81` `FORCE RLS` tables; **`10C` Custom Domains NOT started**).

Starting baseline: Phase `10A` closure commit **`df67b1873b0b4060fe4c4eea29ab62c90f54b2b3`** (remote CI **`52690720504`**, **`5/5` passed**; `745/745` backend across `138` suites; `436/436` Vitest across `98` files; persistent PostgreSQL `V063`, `63/63` applied, `0` failed, `81` `FORCE RLS` tables).

## Checkpoint Matrix

| Checkpoint | Scope                                                                              | Commit                                     | Remote CI             | Status / Marker                                    |
| ---------- | ---------------------------------------------------------------------------------- | ------------------------------------------ | --------------------- | -------------------------------------------------- |
| **10B.1**  | Theme revision persistence (`V064`), constrained schema & WCAG contrast validation | `94088d787bb5f129c119aa049fd87daa60e482ea` | `52696733087` (`5/5`) | `PHASE_10B1_THEME_REVISION_FOUNDATION_VERIFIED`    |
| **10B.2**  | Accessible merchant theme editor (`/storefront/theme`), contrast UI & live QA      | `5066674fd334c1fe54280dbc82ba18ef04116b1f` | `52701481982` (`5/5`) | `LIVE_10B2_THEME_EDITOR_OK`                        |
| **10B.3**  | Storefront page draft editor (`/storefront/pages`), section authoring & live QA    | `a04d327c6da9427dabc409599566eea9d3be1f32` | `52706043511` (`5/5`) | `LIVE_10B3_STOREFRONT_PAGE_EDITOR_OK`              |
| **10B.4**  | Signed draft preview tokens, `/preview/**` SSR storefront rendering & live QA      | `7b8f44c` + `0cd1f65` (Gitleaks fix)       | `52722840917` (`5/5`) | `LIVE_10B4_SIGNED_STOREFRONT_PREVIEW_OK`           |
| **10B.5**  | Atomic publish, rollback, Redis fenced multi-instance invalidation & CDN stub      | `59a75979207013fa2eb65f10c852375f6c6a2a3d` | `52730463447` (`5/5`) | `LIVE_10B5_PUBLISH_ROLLBACK_CACHE_INVALIDATION_OK` |
| **10B.6**  | Integrated multi-brand acceptance, full regression, persistent `V063 -> V064`      | `b404cfa13d213afb6c096711621417fd14df13d4` | `52746300489` (`5/5`) | `LIVE_10B6_WHITE_LABEL_STOREFRONT_CLOSURE_OK`      |

---

## Existing Capability Reuse Matrix (`10B.1`–`10B.3`)

| Capability                   | Existing Implementation                                                                              | Required Extension                                                                                                    | Schema Impact                         |
| ---------------------------- | ---------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------- | ------------------------------------- |
| Theme persistence & revision | `V021`: `public.themes` (`FORCE RLS`, `uk_themes_single_published`, `uk_themes_tenant_revision`)     | Add `schema_version`, `based_on_theme_id`, author attribution, `uk_themes_single_draft`, immutability trigger         | `V064` additive columns/index/trigger |
| Page draft persistence       | `V021`: `public.pages`, `public.page_sections` (`FORCE RLS`, `SELECT/INSERT/UPDATE` only)            | Add `based_on_page_id`, author attribution, replace unscoped slug unique index with `uk_pages_tenant_single_draft_slug` | `V064` (no `V065` needed for `10B.3`) |
| Theme schema & contrast      | `ThemeSettings`, `StorefrontSchemaPolicy`, `packages/ui/src/theme/storefrontTheme.ts`, `ADR-016`     | Add `ThemeContrastPolicy`, optional `logoMediaId`, CSS injection guards, NFC normalization, `RESERVED_PAGE_SLUGS`     | None                                  |
| Media ownership              | `public.product_images` (`V016`, `PUBLISHED` + `active=true`, ClamAV-scanned derivatives)            | Narrow `CatalogReadFacade.isPublishedTenantMedia` & `listPublishedTenantMedia`                                        | None                                  |
| Public storefront rendering  | `StorefrontController`, `/storefront-theme.css`, `buildSafeThemeCssSheet`, `parseSafeRichText`       | Unchanged — queries strictly `status = 'PUBLISHED'`; drafts remain private                                            | None                                  |
| Merchant auth & RBAC         | `MerchantWorkspaceFilter`, `WorkspacePermission.THEME_PUBLISH`, `MerchantAuthorizationGuard`, audit | `MerchantThemeController` (`/api/v1/merchant/storefront/theme/**`, `.hasRole("MERCHANT")`)                          | None                                  |

---

## 10B.1 — Theme Revision Foundation (`PHASE_10B1_THEME_REVISION_FOUNDATION_VERIFIED`)

### Implemented Changes

- **Migration (`V064__storefront_theme_and_page_drafts.sql`, pure LF; `V001`–`V063` unmodified; persistent Compose DB stays `V063`):**
  - Extended `public.themes` with `schema_version` (`1..100`, default `1`), `based_on_theme_id` (composite tenant FK), `created_by_user_id`, `updated_by_user_id`, partial unique index `uk_themes_single_draft` (`WHERE status = 'DRAFT'`), and `idx_themes_tenant_status_rev`.
  - Added `public.guard_published_theme_immutability()` trigger (`BEFORE UPDATE`, `SET search_path = public`, `REVOKE ALL FROM PUBLIC`) blocking mutation of `PUBLISHED` and `ARCHIVED` theme snapshots while permitting `PUBLISHED -> ARCHIVED` (for `10B.5`) and idempotent unattributed baseline seeding (`version = 1`, `revision = 1`, `created_by_user_id IS NULL`).
  - Prepared `public.pages` for `10B.3` with `based_on_page_id` (composite tenant FK), `created_by_user_id`, `updated_by_user_id`, replacing `uk_pages_tenant_unscoped_slug` with `uk_pages_tenant_single_draft_slug` (`WHERE status = 'DRAFT'`).
  - **Table & RLS counts:** `64` migrations, **`81` `FORCE RLS` tables** (zero new tables, zero `DELETE`/`TRUNCATE` grants to `app_runtime`).
- **Constrained schema, media & contrast policy (`storefront` & `catalog`):**
  - Added `ThemeContrastPolicy.java` implementing deterministic WCAG 2.2 AA relative luminance (`onAccentColor` vs `accentColor` `>= 4.5:1`, `accentColor` vs `#FAFAF8` canvas and `#FFFFFF` surface `>= 3.0:1`, automatic `ADR-016` `#171717` `accentInk` fallback reporting, and read-only protected baseline token checks). Returns actionable `FieldViolation` pointers without silently mutating merchant colors.
  - Extended `ThemeSettings` with backward-compatible optional `logoMediaId` (`@JsonInclude(NON_NULL)`), `StorefrontTheme` and `StorefrontPage` with draft attribution fields (backward-compatible constructors retained).
  - Hardened `StorefrontSchemaPolicy` with NFC normalization, `CSS_INJECTION_PATTERN` (`url(`, `expression(`, `@import`, `var(`, `--*:`), `CSS_DELIMITER_PATTERN`, expanded unsafe URI matching, and `RESERVED_PAGE_SLUGS`.
  - Added `CatalogReadFacade.isPublishedTenantMedia` and `listPublishedTenantMedia` reusing `ProductImageJdbcRepository`.
- **Merchant theme draft APIs (`MerchantThemeController`, `MerchantThemeService`, `MerchantThemeDtos`, `StorefrontSecurityConfigurer`):**
  - `GET /api/v1/merchant/storefront/theme` (`ETag` = draft version or `"0"`, `Cache-Control: no-store`).
  - `GET /api/v1/merchant/storefront/theme/draft` (`404` when absent).
  - `PUT /api/v1/merchant/storefront/theme/draft` (`If-Match: "0"` create / `>= 1` optimistic update, `THEME_PUBLISH` permission, `THEME_DRAFT_CREATED`/`THEME_DRAFT_UPDATED` audit, `400 MALFORMED_REQUEST` on unknown fields, `412 PRECONDITION_FAILED` on stale/concurrent conflicts, `422 VALIDATION_FAILED` on schema/contrast/cross-tenant media).
  - `POST /api/v1/merchant/storefront/theme/draft/validate` (non-mutating schema + media + contrast evaluation).
  - `GET /api/v1/merchant/storefront/theme/media` (tenant-scoped published asset list).
  - Zero publishing/rollback endpoints implemented; `FailClosedEntitlementChecker` untouched.
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*`, exported new theme DTOs from `packages/api-client/src/index.ts`.

### Acceptance Evidence (`10B1-01`–`10B1-20`)

| IDs                | Verification                                                                                     | Result |
| ------------------ | ------------------------------------------------------------------------------------------------ | ------ |
| `10B1-01`–`08`     | `ThemeContrastAndSchemaUnitTests` (`3/3`) + `StorefrontSchemaAndCatalogPolicyUnitTests` (`6/6`)  | `PASS` |
| `10B1-09`–`17`     | `MerchantThemeDraftIntegrationTests` (`2/2` incl. concurrent `200`/`412` & immutability trigger) | `PASS` |
| `10B1-18`–`19`     | `PostgresRolesAndFlywayIntegrationTest` (`9/9`), `PopulatedV042ToV043UpgradeIntegrationTest` (`1/1`), `V063→V064` test | `PASS` |
| Architecture & API | `ModuleArchitectureTests` (`2/2`), `OpenApiContractSyncTest` (`1/1`, zero drift)                 | `PASS` |
| Static checks      | Spotless (`928` Java + `8` format files), Checkstyle (`0` violations)                            | `PASS` |

- **Persistent DB preservation:** Compose `commerceos-postgres` verified read-only untouched at **`V063` (`063|63|0`)**; all `V064` tests ran strictly on disposable Testcontainers PostgreSQL.
- **Remote CI verification:** Commit `94088d787bb5f129c119aa049fd87daa60e482ea`, GitHub Actions run **`52696733087`** (**`5/5` passed**: `750/750` backend tests, `0` Checkstyle violations, `191` CycloneDX components).

---

## 10B.2 — Accessible Merchant Theme Editor (`LIVE_10B2_THEME_EDITOR_OK`)

### Implemented Changes

- **Zero backend, migration, or OpenAPI changes** — consumes Phase `10B.1` endpoints directly (`/api/v1/merchant/storefront/theme{,/draft,/media}`).
- **Route & RBAC integration:** Registered lazy-loaded `/storefront/theme` (`storefront-theme`, `Palette` icon, `THEME_PUBLISH` route guard & tenant-scoped query keys `storefrontTheme`/`storefrontThemeMedia`).
- **Editor UI (`apps/merchant-dashboard/src/features/storefront/`):**
  - `api/theme-api.ts` — typed API wrappers (`ETag`/`If-Match`, `X-Tenant-Id`).
  - `validation/theme-validation.ts` — client mirror of `ThemeContrastPolicy` & `StorefrontSchemaPolicy` (NFC/CSS/URI/HTML guards, exact relative-luminance contrast ratios reusing `@commerceos/ui` `computeContrastRatio`).
  - `components/ContrastFeedbackPanel.tsx` — icon + text + badge + measured ratio + swatch feedback for all required (`>= 4.5:1` / `>= 3.0:1`) and advisory (`#171717` `accentInk` fallback) checks (`role="status"` / `role="alert"`, `aria-live="polite"`).
  - `components/ThemeLocalPreview.tsx` — explicitly labeled `"Editor sample (not Phase 10B.4 signed preview)"` using shared `resolveSafeStorefrontTheme` (zero fake Publish/Preview buttons).
  - `pages/ThemeEditorPage.tsx` — keyed `<ThemeEditorForm key={...} />`, paired color picker + hex input, preset/font/layout selects, optional workspace published logo selector, accessible navigation link add/remove/move up/down, footer tagline & policy-link toggle, `beforeunload` + `ConfirmDialog` (`destructive`) discard protection, saved banner surviving post-save refetch, `412` stale conflict reload recovery, and network-error edit preservation.
- **Verification & Evidence:**
  - `theme-editor-10b2.test.tsx` (`4/4` tests).
  - Workspace gates: Prettier clean, `6/6` typecheck, `0/0` ESLint, **`440/440` Vitest across `99` files** (`182/41` merchant, `237/54` storefront), `6/6` production builds, `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 2 moderate`), `git diff --check` clean.
  - Backend JAR repackaged with `V064` & `MerchantThemeController` (`191` CycloneDX components).
  - Live Playwright acceptance (`apps/merchant-dashboard/e2e/verify-10b2.mjs` → `docs/evidence/phase-10b/verify-10b2-results.json`): **`LIVE_10B2_THEME_EDITOR_OK`** across Kitroom & Loomcraft (`10B2-01`–`10B2-16` PASS, `0` total / `0` critical-or-serious axe violations across 3 states × 5 WCAG tags, `0` overflow across 8 widths `[320..1920]`, `5` visually inspected PNG captures `docs/evidence/phase-10b/10b2-*.png`, `0` console/page errors).
  - Persistent Compose PostgreSQL verified untouched at **`V063` (`063|63|0`)**; disposable clone ran `064|64|0`.
- **Remote CI verification:** Commit `5066674fd334c1fe54280dbc82ba18ef04116b1f`, GitHub Actions run **`52701481982`** (**`5/5` passed**: Hygiene `20s`, OpenAPI `1m41s`, Frontend `3m29s`, Backend `15m9s`, SCA/SBOM/Container `4m29s`).

---

## 10B.3 — Storefront Page Draft Editor (`LIVE_10B3_STOREFRONT_PAGE_EDITOR_OK`)

### Implemented Changes

- **Zero `V065` migration needed:** Reused `V064`'s `public.pages` draft attribution columns and `uk_pages_tenant_single_draft_slug` index, plus `V021`'s `SELECT/INSERT/UPDATE`-only `app_runtime` grants (`64` migrations, **`81` `FORCE RLS` tables**).
- **Delete-free immutable draft history (`StorefrontJdbcRepository`, `MerchantPageDtos`, `MerchantPageService`, `MerchantPageController`):**
  - `GET /api/v1/merchant/storefront/pages` — lists published + active draft pages merged by slug (`THEME_PUBLISH`, `no-store`).
  - `GET /api/v1/merchant/storefront/pages/{slug}` — separates immutable `published` snapshot from editable `draft` with `ETag` (`draft.version` or `"0"`).
  - `POST /api/v1/merchant/storefront/pages` — creates new private `DRAFT` page (`201 Created`, `ETag: "1"`, rejects `RESERVED_PAGE_SLUGS` incl. `home` with `422`, rejects duplicate slugs & concurrent slug races with `409 CONFLICT`).
  - `PUT /api/v1/merchant/storefront/pages/{slug}/draft` — creates draft overlay (`If-Match: "0"` -> `201`, incl. editing existing published `home` & policy pages) or updates existing draft (`If-Match: >= 1` -> `200`) by atomically archiving the prior `DRAFT` row and inserting the successor revision + sanitized `page_sections` (`position = 0..n-1`). Zero `DELETE` grants required; `412 PRECONDITION_FAILED` on stale or concurrent conflicts.
  - Enforces `StorefrontSchemaPolicy` (title, SEO, body plain text, strict section-type & prop allowlists rejecting raw HTML, scripts, CSS expressions, unsafe URIs, unknown props such as `imageUrl`/`html`, and oversized JSON). Emits `PAGE_DRAFT_CREATED` / `PAGE_DRAFT_UPDATED` tenant audits.
  - Public `GET /api/v1/storefront/pages/{slug}` and `GET /api/v1/storefront/config` remain strictly `status = 'PUBLISHED'` only.
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*` (`OpenApiContractSyncTest` passed), exported 8 page DTO types from `packages/api-client/src/index.ts`.
- **Frontend UI (`/storefront/pages`, lazy chunk `PagesEditorPage-CdtVGm2F.js` `22.71 kB` / `6.92 kB` gzip):**
  - Added `pages-api.ts`, `pages-validation.ts`, `PagesEditorPage.tsx`, route/nav/permission/query-key wiring (`THEME_PUBLISH` guard, `FileText` icon).
  - Supports page listing with Draft/Published badges, creating new draft pages (reserved slugs blocked), locked slugs on existing pages, SEO metadata & plain-text body editing (with counsel-review note — zero fabricated legal copy), structured section authoring across all 6 block types with accessible Move Up / Move Down / Add / Remove controls, `beforeunload` + `ConfirmDialog` (`destructive`) discard protection, saved banner surviving refetch, and `412` conflict reload recovery. Zero fake Publish or Preview buttons.
  - **Bug caught & fixed during visual QA:** Initial `10b3-01` capture revealed `pages-validation.ts` reused the theme CSS delimiter regex (`/[;{}<>\\]/`), flagging normal prose semicolons (`;`) in seeded `/about` copy. Split out `hasDisallowedMarkupOrUnsafeUri` (matching backend `assertNoControlOrUnsafeMarkup`) for page prose while keeping strict CSS-delimiter checks for theme settings and relative hrefs; added regression assertions in Vitest and `verify-10b3.mjs` and re-verified clean screenshots.
- **Verification & Evidence:**
  - Backend: `Spotless` (`932` Java files), `Checkstyle` (`0` violations), targeted suites (`MerchantPageDraftIntegrationTests`, `MerchantThemeDraftIntegrationTests`, `ModuleArchitectureTests`, `ThemeContrastAndSchemaUnitTests`) **`8/8` passed**, `OpenApiContractSyncTest` passed, JAR repackaged (`191` CycloneDX components).
  - Frontend: Prettier clean, `6/6` typecheck, `0/0` ESLint, **`443/443` Vitest across `100` files** (`185/42` merchant, `237/54` storefront), `6/6` production builds, `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 2 moderate`), `git diff --check` clean; post-fix rerun passed `7/7` (`theme-editor-10b2` + `page-editor-10b3`), `6/6` typecheck, `0/0` ESLint, merchant build.
  - Live Playwright acceptance (`apps/merchant-dashboard/e2e/verify-10b3.mjs` → `docs/evidence/phase-10b/verify-10b3-results.json`): **`LIVE_10B3_STOREFRONT_PAGE_EDITOR_OK`** across Kitroom & Loomcraft (`0` total / `0` severe axe violations across 3 states × 5 WCAG tags, `0` overflow across 8 widths `[320..1920]`, `5` visually inspected PNG captures `docs/evidence/phase-10b/10b3-*.png`, `0` console/page errors).
  - Persistent Compose PostgreSQL verified untouched at **`V063` (`063|63|0`)**; disposable clone ran `064|64|0`.
  - Minor pre-existing observation: on `1440×900` scrollable sidebar screenshots (`10b2-04`, `10b3-04`), the `overflow-y-auto` nav clips bottom items until scrolled; full-page `10b2-01` & `10b3-01` confirm all links render cleanly without overlap.
- **Remote CI verification:** Commit `a04d327c6da9427dabc409599566eea9d3be1f32`, GitHub Actions run **`52706043511`** (**`5/5` passed**).

---

## 10B.4 — Secure Signed Draft Previews (`LIVE_10B4_SIGNED_STOREFRONT_PREVIEW_OK`)

### Implemented Changes

- **Zero `V065` migration:** Reuses `V064` `themes`/`pages`/`page_sections` revision rows and `FORCE RLS` (`64` migrations, **`81` `FORCE RLS` tables**).
- **Cryptographic token & cross-module ingress verification (`tenancy`, `storefront`):**
  - Added `SignedHostVerificationService` in `tenancy.application` exporting `InternalHostSignatureVerifier.verify` across the Modulith DAG cleanly.
  - Added `StorefrontProperties.PreviewProperties` (`signingKey`, `tokenTtl`, `storefrontScheme`, `storefrontPort`, `@ConstructorBinding` on canonical record constructor) configured via `application.yml` & `application-local.yml`.
  - Added `StorefrontPreviewTokenService` issuing domain-separated HMAC-SHA256 tokens (`v1.<b64url(claims)>.<b64url(hmac)>`, key derivation domain `"commerceos:storefront-preview-token:v1"`, `purpose = "STOREFRONT_DRAFT_PREVIEW"`, `replayPolicy = "MULTI_READ_READONLY"`, constant-time `MessageDigest.isEqual`, max 30m TTL) bound to `tenantId`, normalized `host`, `themeRevisionId`, `themeVersion`, `themeKind`, and optional `pageSlug`/`pageId`/`pageKind`.
  - Added `StorefrontPreviewService`, `StorefrontPreviewDtos`, `MerchantPreviewController` (`POST /api/v1/merchant/storefront/preview-tokens`, `THEME_PUBLISH`, `STOREFRONT_PREVIEW_TOKEN_ISSUED` tenant audit), and `StorefrontPreviewController` (`POST /api/v1/storefront-preview/resolve`, reads `X-Preview-Token`, rejects client `X-Tenant-Id`, enforces signed `X-Internal-Tenant-Host` + host match, allows unpublished tenant preview without mutating `storefront_published`, rejects superseded drafts with `409 CONFLICT`, re-validates schema/contrast/media, returns `private, no-store, max-age=0`, `X-Robots-Tag: noindex, nofollow`, `Referrer-Policy: no-referrer`, `Vary: Host, X-Preview-Token`).
  - Permitted strictly `POST /api/v1/storefront-preview/resolve` in `StorefrontSecurityConfigurer`; `/api/v1/storefront/**` and `TenantHostResolver` remain untouched and `PUBLISHED`-only.
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*`, exported `IssuedPreviewTokenResponse`, `IssuePreviewTokenRequest`, and `StorefrontPreviewSnapshotResponse`.
- **Storefront `/preview/**` SSR rendering (`apps/storefront`):**
  - Added `lib/preview/preview-session.ts` (`cos_preview` / `__Host-cos_preview`, `X-Preview-Token` sent via `options.headers` so `server-client.ts` strips only untrusted headers, `applyPreviewSecurityHeaders`).
  - Added `app/preview/enter/route.ts` (exchanges `?token=` into `HttpOnly; SameSite=Lax; Path=/` cookie and `303` redirects using request `host` header to `/preview` or `/preview/pages/<slug>`, stripping token from URL), `app/preview/exit/route.ts` (clears preview cookies and `303` redirects to `/preview?status=exited`), and `app/preview/theme.css/route.ts` (serves draft `buildSafeThemeCssSheet` with `private, no-store` and `403` on invalid token).
  - Added `DraftPreviewBanner.tsx`, `PreviewErrorView.tsx`, `app/preview/page.tsx`, and `app/preview/pages/[slug]/page.tsx` rendering the real `PublishedStorefrontShell`, `StorefrontHome`, and `PolicyPageView` with `themeStylesheetHref="/preview/theme.css"` and `robots: { index: false, follow: false }`.
  - Added `/preview` to `PRIVATE_OR_SYSTEM_PREFIXES` (`indexing-policy.ts`), `Disallow: /preview` (`sitemap.ts`), and `Referrer-Policy: no-referrer` on `/preview/**` (`src/proxy.ts`).
- **Merchant dashboard (`apps/merchant-dashboard`):**
  - Added `preview-api.ts` and `SignedPreviewAction.tsx` wired into `ThemeEditorPage.tsx` and `PagesEditorPage.tsx` with unsaved-edit notice.
- **Verification & Evidence:**
  - Backend: `Spotless` (`939`/`8`), `Checkstyle` (`0`), `ModuleArchitectureTests` (`2/2`), `StorefrontPreviewIntegrationTests` (`1/1`), `OpenApiContractSyncTest`, JAR repackaged (`191` CycloneDX components).
  - Workspace: `signed-preview-10b4.test.ts` (`3/3`), `446/446` Vitest across `101` files (`185/42` merchant, `240/55` storefront), `6/6` typecheck, `0/0` ESLint, `6/6` production builds, `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 2 moderate`).
  - Live Playwright acceptance (`apps/merchant-dashboard/e2e/verify-10b4.mjs` → `docs/evidence/phase-10b/verify-10b4-results.json`): **`LIVE_10B4_SIGNED_STOREFRONT_PREVIEW_OK`** — Kitroom merchant issuance, token stripped from URL, `HttpOnly` cookie, `private, no-store`, `X-Robots-Tag: noindex, nofollow`, strict CSP without `unsafe-inline`/`unsafe-eval`, `/preview/theme.css` serves `#1E3A8A`, public `/` & `/sitemap.xml` & `/robots.txt` completely isolated, draft custom page preview, `Exit preview` clears cookie to `/preview?status=exited`, cross-tenant Loomcraft replay denied, `CATALOG` user denied `403`, `0` total / `0` severe axe violations across `storefront-preview-home` & `storefront-preview-page` (5 WCAG tags), `0` overflow across 8 widths `[320..1920]`, `4` visually inspected PNG captures (`docs/evidence/phase-10b/10b4-*.png`), persistent Compose PostgreSQL preserved at **`V063` (`063|63|0`)**.
- **Remote CI verification:** Commits `7b8f44c7dfcd6484d05e74ad5d1c07854ecff20f` + Gitleaks literal cleanup `0cd1f6566410de7216c8f258eca6ddc78034776c` (replaced synthetic preview token literal in `signed-preview-10b4.test.ts` and recorded historical fingerprint in `.gitleaksignore`), GitHub Actions run **`52722840917`** (**`5/5` passed**: OpenAPI `1m33s`, Hygiene `17s`, Frontend `3m18s`, Backend `18m8s`, SCA/SBOM/Container `3m51s`).

---

## 10B.5 — Atomic Publishing, Rollback & Multi-Instance Cache Invalidation (`LIVE_10B5_PUBLISH_ROLLBACK_CACHE_INVALIDATION_OK`)

### Implemented Changes

- **Zero `V065` migration:** Reuses `V064` `themes`/`pages`/`page_sections` (`guard_published_theme_immutability()` allows `PUBLISHED -> ARCHIVED` and `DRAFT -> PUBLISHED`, zero `DELETE` grants) and `V002` `public.outbox_events` / `public.audit_logs`.
- **Tenant-scoped, revision-fenced Redis cache & outbox invalidation (`storefront.internal.cache`):**
  - Added `StorefrontProperties.CacheProperties` (`enabled = true`, `ttl = 60s`, max `300s`).
  - Added `StorefrontCacheService` using tenant-scoped keys (`cos:sf:v1:{tenantId}:{gen,theme,slugs,page:{slug},fence:{scope}}`) and atomic Lua scripts (`SET_IF_GEN_MATCH_LUA`, `FENCED_INVALIDATE_LUA`) preventing stale refills and out-of-order regressions. Zero `FLUSHDB`/`FLUSHALL`/global key scans; fail-open to PostgreSQL on Redis outage; draft previews bypass cache completely.
  - Added `StorefrontCacheInvalidationOutboxHandler` (`STOREFRONT_CONTENT_INVALIDATED`, consumer group `STOREFRONT_CACHE`, idempotent, surfaces Redis outage as retryable `OutboxHandlingException`).
  - Added `StorefrontCdnPurgePort` + honest `NoOpCdnPurgeAdapter` stub (structured logging only; no real CDN vendor/credentials/HTTP calls claimed).
  - Wired `StorefrontReadService` to cache published theme, published page slug index, and published pages only (keeping merchant profile, catalog categories/filters/products, inventory, and 404s live).
- **Atomic publishing & immutable copy-on-rollback (`StorefrontPublishDtos`, `StorefrontPublishService`, `MerchantPublishController`):**
  - `GET /api/v1/merchant/storefront/theme/revisions` & `GET /api/v1/merchant/storefront/pages/{slug}/revisions` (`THEME_PUBLISH`, `no-store`).
  - `POST /api/v1/merchant/storefront/theme/publish`, `/theme/rollback`, `/pages/{slug}/publish`, `/pages/{slug}/rollback` — require `THEME_PUBLISH`, fresh MFA step-up (`StepUpVerifier`), strong numeric `If-Match`, deterministic `FOR UPDATE` row locking, schema/contrast/published-media re-validation (including on rollback), `tenants.storefront_published` preservation, `FailClosedEntitlementChecker` intact, atomic archive + promote/copy, `audit_logs`, durable `STOREFRONT_CONTENT_INVALIDATED` outbox event using DB-monotonic `SUM(version)` sequence, and `afterCommit` best-effort invalidation hint.
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*` (`OpenApiContractSyncTest 1/1`), exported 5 publish/history/rollback DTOs.
- **Merchant Dashboard UI (`ThemeEditorPage.tsx`, `PagesEditorPage.tsx`, `publish-api.ts`, `RevisionHistoryPanel.tsx`, `usePublishStepUp.ts`):**
  - Wired `Publish draft` (`ConfirmDialog`), `Revision history & rollback` (`Restore` on `ARCHIVED` rows, dirty-edit guard), `usePublishStepUp` MFA retry on `MFA_STEP_UP_REQUIRED`, authoritative refetch, and dynamic success titles (`Theme published`, `Theme revision restored`, `Page published`, `Page revision restored`). Removed `"Phase 10B.5"` placeholder copy and updated `ThemeLocalPreview` badge to `"Editor sample (not live storefront)"`.
- **Verification & Evidence:**
  - Backend: `Spotless` (`947`/`8`), `Checkstyle` (`0`), `ModuleArchitectureTests` (`2/2`), `StorefrontPreviewIntegrationTests` (`1/1`), `StorefrontPublishAndCacheIntegrationTests` (`2/2` covering prewarm/invalidation, RBAC `403`, `If-Match` `412`, concurrent `[200, 409]`, out-of-order & duplicate outbox fencing, immutable rollback, unsafe archived `422`, unpublished tenant `403`, Redis outage fail-open & retryable outbox error), `OpenApiContractSyncTest` (`1/1`), JAR repackaged (`105,245,685` bytes, `191` CycloneDX components).
  - Frontend: `typecheck` (`6/6`), `eslint .` (`0/0`), `theme-editor-10b2` (`4/4`), `page-editor-10b3` (`3/3`), `publish-rollback-10b5` (`2/2`), merchant build (`ThemeEditorPage` `23.70 kB`, `PagesEditorPage` `26.51 kB`).
  - Live multi-instance Playwright acceptance (`apps/merchant-dashboard/e2e/verify-10b5.mjs` → `docs/evidence/phase-10b/verify-10b5-results.json`): **`LIVE_10B5_PUBLISH_ROLLBACK_CACHE_INVALIDATION_OK`** across **2 independent Next.js storefront instances (`:3125` & `:3126`)** sharing disposable backend, `local,worker` outbox processor (`3` `PUBLISHED` `STOREFRONT_CONTENT_INVALIDATED` events), and Redis — prewarm → theme publish → both nodes serve `Kitroom Live Published` (`#1E3A8A`) while Loomcraft stays unchanged → rollback Rev 1 → both nodes restore original brand → custom page `404` before publish → `200` on both nodes after publish. `0` total / `0` severe axe violations across 5 WCAG tags, `0` overflow across 8 widths `[320..1920]`, `4` visually inspected PNG captures (`docs/evidence/phase-10b/10b5-*.png`), persistent Compose PostgreSQL preserved at **`V063` (`063|63|0`)**.
- **Remote CI verification:** Commit `59a75979207013fa2eb65f10c852375f6c6a2a3d`, GitHub Actions run **`52730463447`** (**`5/5` passed**: Hygiene `25s`, OpenAPI `1m53s`, Frontend `2m41s`, Backend `20m2s`, SCA/SBOM/Container `4m19s`).

---

## 10B.6 — Integrated Multi-Brand Acceptance, Full Regression, Persistent DB Upgrade & Closure (`LIVE_10B6_WHITE_LABEL_STOREFRONT_CLOSURE_OK`)

### Golden Journeys (`A–N`)

| Journey | Scenario                                                                          | Evidence                                                                 | Result |
| ------- | --------------------------------------------------------------------------------- | ------------------------------------------------------------------------ | ------ |
| `A`     | Distinct white-label brands (`Kitroom` & `Loomcraft`) isolated on 2 nodes         | `verify-10b6.mjs` (`10b6-01`, `10b6-02`, `10b6-03`)                      | `PASS` |
| `B`     | Unsafe contrast / invalid theme rejected (`422`) without mutating live store      | `verify-10b6.mjs` + `ThemeContrastAndSchemaUnitTests`                    | `PASS` |
| `C`     | Saved theme & custom page drafts stay private (`404` publicly)                    | `verify-10b6.mjs` + `MerchantPageDraftIntegrationTests`                  | `PASS` |
| `D–E`   | Signed draft preview renders real storefront (`noindex`/`no-store`); cross-tenant rejected | `verify-10b6.mjs` + `StorefrontPreviewIntegrationTests` (`1/1`)   | `PASS` |
| `F–H`   | Atomic publish updates theme + footer page slug across both nodes; Loomcraft untouched | `verify-10b6.mjs` (`10b6-01`, `10b6-02`, `10b6-03`, outbox `PUBLISHED`) | `PASS` |
| `I`     | Immutable copy-on-rollback restores Rev 1 across both nodes                       | `verify-10b6.mjs` + `StorefrontPublishAndCacheIntegrationTests` (`2/2`)  | `PASS` |
| `J`     | Unpublished tenant activation gate (`storefront_published = false`) preserved     | Covered by `StorefrontPreviewIntegrationTests` & `StorefrontPublishAndCacheIntegrationTests` (`403`) | `PASS` |
| `K`     | `CATALOG` user denied `403` across theme, page, preview, publish, rollback        | `verify-10b6.mjs`                                                        | `PASS` |
| `L–N`   | Zero axe violations (5 WCAG tags), zero overflow (8 widths), clean DB upgrade     | `verify-10b6-results.json`, `PERSISTENT_V063_TO_V064_UPGRADE_OK`         | `PASS` |

### Full Local Regression Evidence

- **Backend `mvnw clean verify`:** **`754/754` tests across `143` Surefire suites** (`0` failures, `0` errors, `0` skipped); Spotless clean (`947` Java + `8` formatting files); Checkstyle **`0` violations**; Spring Modulith + ArchUnit passed; CycloneDX BOM **`191` components**; packaged JAR **`105,245,685` bytes**.
- **Solo workspace gates (all exit `0`):** `pnpm openapi:check`, `pnpm format:check`, `pnpm -r peers check`, `pnpm typecheck` (`6/6`), `pnpm lint` (`0/0`), `pnpm -r --workspace-concurrency=1 test` (**`448/448` Vitest across `102` files**: `187/43` merchant, `240/55` storefront, `21/4` shared packages), `pnpm build` (`6/6`), `pnpm audit --audit-level=high` (`0` high/critical; `1 low | 2 moderate`), `git diff --check` clean.

### Persistent PostgreSQL Upgrade (`V063 → V064`)

- **Pre-upgrade backup:** `C:\Projects\commerceos-backups\commerceos-pre-10b6-v063-20261230T115936Z.dump` (**`752,044` bytes**, SHA-256 **`7f4e9df7a756b5377fc1c6efbb4dda1c87f4c03fa541d6d19970e33c8068efe6`**) + `.sha256` sidecar; all 6 prior backups preserved.
- **Disposable restore rehearsal:** `063|63|0`, `FORCE RLS = 81`, `tenants=2 themes=2 pages=14 sections=14 orders=0`, checksum MD5 `9e945b5e7f9667b70f1ad2f1bafc842c` (`DISPOSABLE_RESTORE_OK`; 2 expected `ALTER DEFAULT PRIVILEGES FOR ROLE rls_lookup_owner` warnings ignored under `--role=migration_owner`).
- **`MigrationRunnerMain` Pass 1:** `MIGRATION_OK version=064 applied=1 flyway_elapsed_ms=926 elapsed_ms=1292`.
- **`MigrationRunnerMain` Pass 2 (idempotent):** `MIGRATION_OK version=064 applied=0 flyway_elapsed_ms=590 elapsed_ms=1081`.
- **Post-upgrade invariants:** `064|64|0`, **`81` `FORCE RLS` tables**, `tenants=2 themes=2 pages=14 sections=14 orders=0`, historical `V001`–`V063` checksum MD5 unchanged (`9e945b5e7f9667b70f1ad2f1bafc842c`), `trg_themes_guard_immutability` trigger active (`1`), `uk_themes_single_draft` & `uk_pages_tenant_single_draft_slug` indexes active (`2`), `DELETE`/`TRUNCATE` grants to `app_runtime` on `themes`/`pages`/`page_sections` = **`0`**.
- **Dual packaged JAR boot (`V064`):** `API` `/actuator/health` HTTP `200` `{"groups":["liveness","readiness"],"status":"UP"}`; `worker` `:8082/healthz` HTTP `200` `{"status":"UP","dbUp":true,"loopHealthy":true,...}` (`DUAL_JAR_BOOT_V064_OK`).

### Preserved External / Deferred Gates

- **`10C`** (custom domains, DNS proof, Caddy `ask` TLS), **`10D`** (SaaS billing), **`10E`** (`FailClosedEntitlementChecker` remains active), **`10F`–`10G`**, and **`Remaining 10P`** (actual production deployment deferred per `ADR-017`).
- External/manual gates unchanged: `R-01`–`R-05`, `R-07`, `EMAIL-01`, `ENT-01`, `TLS-01`, `PITR-01`, `KMS-01`, `MON-01`, `CADDY-CVE`, `A11Y-01` (`MANUAL_NVDA_PENDING`), `GH-01` (`MAIN_PROTECTED=False`), `DEP-01` (`1 low | 2 moderate`), real CDN provider purge (`NoOpCdnPurgeAdapter` stub active), real Razorpay/Shiprocket/notification sender verifications.
