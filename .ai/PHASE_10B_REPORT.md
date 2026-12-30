# CommerceOS — Phase 10B Report (Theme Draft, Signed Preview, Publish & Rollback)

Last updated: `2026-12-30` | Scope: **Phase `10B.1`–`10B.3`** (`10B.4` signed preview, `10B.5` publish/rollback, and `10B.6` closure/persistent DB upgrade NOT started in this batch; persistent Compose PostgreSQL remains at **`V063`** throughout `10B.1`–`10B.3`).

Starting baseline: Phase `10A` closure commit **`df67b1873b0b4060fe4c4eea29ab62c90f54b2b3`** (remote CI **`52690720504`**, **`5/5` passed**; `745/745` backend across `138` suites; `436/436` Vitest across `98` files; persistent PostgreSQL `V063`, `63/63` applied, `0` failed, `81` `FORCE RLS` tables).

## Checkpoint Matrix

| Checkpoint | Scope                                                                              | Commit         | Remote CI    | Status / Marker                                |
| ---------- | ---------------------------------------------------------------------------------- | -------------- | ------------ | ---------------------------------------------- |
| **10B.1**  | Theme revision persistence (`V064`), constrained schema & WCAG contrast validation | Pending commit | Pending push | `PHASE_10B1_THEME_REVISION_FOUNDATION_VERIFIED` |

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
