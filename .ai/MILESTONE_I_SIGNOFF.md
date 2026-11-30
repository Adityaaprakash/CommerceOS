# CommerceOS — Milestone I Security Acceptance & Isolation Evidence

**Status:** **LOCALLY VERIFIED / ACCEPTED (Phase 2D) — FINAL REMOTE MILESTONE I SIGN-OFF PENDING DIRECT GITHUB CHECKPOINT & ALL 5 REMOTE CI GATES**
**Base Checkpoint:** `00ad4cf061124111fd6587541a8da4fce60c07f7` (`main`, Phase 2C CI Run [`46450064392`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/46450064392) passed 5/5)
**Date:** `2026-11-30`

---

## 1. Milestone I Phase Completion Summary

| Phase | Scope | Key Controls & Artifacts Verified | Current Checkpoint State |
|---|---|---|---|
| `1A` | Monorepo & App Foundation | Java 21, Spring Boot `4.2.0`, Next.js + Vite apps, `@commerceos/*` packages | Pushed (`1b06d9b`), CI Verified |
| `1B` | Infra, DB Roles & Flyway | Docker Compose (`postgres:16.15-alpine`, `redis:7.4.12-alpine`, `pgsty/silo`), separated `migration_owner` / `app_runtime` / `NOLOGIN rls_lookup_owner`, `V001` | Pushed (`c674b5b`), CI Verified |
| `1C` | Shared Kernel, DAG & Outbox/Audit | 12 Spring Modulith modules + ArchUnit `1.5.1`, `Money` (INR), `Clock`, RFC 9457 errors, `V002` append-only audit & at-least-once `SKIP LOCKED` fenced outbox | Pushed (`138c45c`), CI Verified |
| `1D` | CI/CD, OpenAPI & Supply-Chain | Spotless, Checkstyle, `@hey-api/openapi-ts` drift check, `.github/workflows/ci.yml` (`5` jobs), Gitleaks `v8.30.1`, Trivy `v0.76.2`, CycloneDX SBOMs, `UID 1001` Dockerfiles | Pushed (`8818949`, `494f970`), CI `5/5` |
| `2A` | Identity Pools, Auth, MFA & CSRF | 3 isolated identity pools (`V003`–`V004`), Argon2id, HttpOnly audience cookies (`__Host-cos_*`), HMAC CSRF, RFC 6238 TOTP (`AES-256-GCM`), recovery codes, Redis Lua fail-closed rate limits | Pushed (`853987e`), CI Verified |
| `2B` | Multi-Tenancy, Host Resolution & RLS | `V005`–`V008`, atomic idempotent provisioning, HMAC `X-Internal-Tenant-Host`, trusted proxy CIDR, `/internal/domains/tls-eligible`, 7 initial `FORCE RLS` tables, `resolve_verified_domain`, transaction-local `app.tenant_id`, plans seed | Pushed (`185c29d`), CI Verified |
| `2C` | Fixed RBAC, Invitations & Support Grants | `V009`–`V011`, 5 `SystemRole`s, 18 permissions, 3 `MANAGER` extra overrides, `X-Tenant-Id` switching, dynamic MFA, last-owner `409` fence, single-use invites, 4-eyes `support_grants`, dual audit composite FK | Pushed (`00ad4cf`, Run `46450064392` `5/5`) |
| `2D` | Adversarial Multi-Tenant Isolation Gate | `TenantIsolationSuite`, 32 parameterized/adversarial isolation tests across Kitroom & Loomcraft, local DB synced (`V008` -> `V011`), Findings `F-01` & `F-02` fixed, security guide & sign-off | **Locally Verified (Uncommitted on `main`)** |

---

## 2. Database & Schema Inventory (`V001`–`V011`)

### 2.1 Flyway Migration Inventory & Persistent Local Sync
Pre-migration backup taken outside repository (`commerceos-pg-backup-v008.dump`, `87,253` bytes, verified via `pg_restore --list`), then local Compose DB synchronized cleanly from `V008` -> `V011` as `migration_owner` with `validate-on-migrate: true`. Existing `kitroom` (`2993ba88-185c-47ff-8bcf-7aa8f2e5d3fa`) and `loomcraft` (`4158bb97-1b7e-4c01-9795-8afa84708621`) remain `ACTIVE` and intact.

| Rank | Version | Script Description | Verified Checksum |
|---|---|---|---|
| `1` | `001` | `foundation` | `2027116936` |
| `2` | `002` | `shared audit outbox` | `-511166232` |
| `3` | `003` | `identity auth` | `-1597267205` |
| `4` | `004` | `remove platform verification tokens` | `-1897466379` |
| `5` | `005` | `tenancy registry domains` | `-1952820213` |
| `6` | `006` | `plans entitlements seed` | `-1427905666` |
| `7` | `007` | `tenant fks and force rls` | `763869269` |
| `8` | `008` | `rls lookup functions` | `1640930846` |
| `9` | `009` | `rbac memberships invitations grants` | `376821219` |
| `10` | `010` | `rbac security definer lookups` | `879495485` |
| `11` | `011` | `audit support grant composite fk` | `-213536760` |

### 2.2 PostgreSQL Tenant Table `FORCE ROW LEVEL SECURITY` Inventory (`9/9`)
Catalog audit (`PostgresRlsAndContextIsolationIntegrationTest`) dynamically discovered all `tenant_id`-bearing tables in `public`. Every tenant-scoped table (`9` total) enforces `ENABLE ROW LEVEL SECURITY`, `FORCE ROW LEVEL SECURITY`, `tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid`, non-null `tenant_id` FK to `tenants(id)`, `migration_owner` ownership, `PUBLIC` revoked, and least-privilege `app_runtime` grants (`DELETE`/`TRUNCATE` denied across all 9; `UPDATE` denied on append-only `audit_logs`).

| Table | `ENABLE` & `FORCE RLS` | `app_runtime` Grants | Composite Tenant FK Coverage |
|---|---|---|---|
| `tenant_settings` | Yes (`f`) -> (`t`/`t`) | `SELECT, INSERT, UPDATE` | N/A (1:1 root tenant FK only) |
| `onboarding_states` | Yes (`t`/`t`) | `SELECT, INSERT, UPDATE` | N/A (1:1 root tenant FK only) |
| `shopper_identities` | Yes (`t`/`t`) | `SELECT, INSERT, UPDATE` | Target (`uk_shopper_identities_tenant_id`) |
| `shopper_sessions` | Yes (`t`/`t`) | `SELECT, INSERT, UPDATE` | Tested (`fk_shopper_sessions_identity` -> `shopper_identities(tenant_id, id)`) |
| `shopper_verification_tokens` | Yes (`t`/`t`) | `SELECT, INSERT, UPDATE` | Tested (`fk_shopper_verification_tokens_identity` -> `shopper_identities(tenant_id, id)`) |
| `audit_logs` | Yes (`t`/`t`) | `SELECT, INSERT` (append-only) | Tested (`fk_audit_logs_tenant_support_grant` -> `support_grants(target_tenant_id, id)`) |
| `outbox_events` | Yes (`t`/`t`) | `SELECT, INSERT, UPDATE` | N/A (root tenant FK only) |
| `memberships` | Yes (`t`/`t`) | `SELECT, INSERT, UPDATE` | Target (`uk_memberships_tenant_id`) |
| `staff_invitations` | Yes (`t`/`t`) | `SELECT, INSERT, UPDATE` | Tested (`fk_staff_invitations_inviter_membership` -> `memberships(tenant_id, id)`) |

_Non-RLS Global Registry Note:_ `tenant_domains` carries `tenant_id` intentionally as a pre-tenant edge host/TLS lookup registry accessed during request ingress via `SECURITY DEFINER resolve_verified_domain(text)` before `TenantContext` exists (`app_runtime` cannot bypass table privileges).

### 2.3 Restricted `SECURITY DEFINER` Lookup Functions (`3/3`)

| Function | Owner | Flags & `search_path` | Purpose & Hardening Verified |
|---|---|---|---|
| `public.resolve_verified_domain(text)` | `rls_lookup_owner` (`NOLOGIN`, `!SUPERUSER`, `!BYPASSRLS`) | `prosecdef = true`, `search_path = pg_catalog, public`, `PUBLIC` revoked | Resolves verified/custom host eligibility pre-tenant without `tenant_domains` runtime grants; ignores malformed/unknown/pending hosts cleanly |
| `public.list_merchant_memberships(uuid)` | `rls_lookup_owner` (`NOLOGIN`) | `prosecdef = true`, `search_path = pg_catalog, public`, `PUBLIC` revoked | Returns active memberships exclusively for `ACTIVE`/`RESTRICTED` tenants bound to authenticated merchant `userId` |
| `public.resolve_staff_invitation(text)` | `rls_lookup_owner` (`NOLOGIN`) | `prosecdef = true`, `search_path = pg_catalog, public`, `PUBLIC` revoked | Resolves hashed 64-hex `token_hash` pre-tenant; requires `PENDING`, unexpired deadline, matching email, and verified merchant session before mutation |

---

## 3. Milestone I Attack-Surface Coverage Inventory

| Surface / Operation | Method / Type | Audience | Tenant Resolution | Required Auth / MFA / Permission | Isolation, Concurrency & Positive/Negative Evidence |
|---|---|---|---|---|---|
| `/api/v1/auth/csrf`, `/session` | `GET` | Origin-bound (`SHOPPER` / `MERCHANT` / `PLATFORM`) | Signed HMAC / trusted storefront origin or control origin | Optional session cookie; rejects foreign audience cookie | Cross-store cookie invisible (`authenticated=false`), duplicate cookie rejected (`403`), multi-header `X-Tenant-Id` rejected (`403`) |
| `/api/v1/auth/register`, `/verify-email`, `/verify-email/resend` | `POST` | `SHOPPER` / `MERCHANT` (`PLATFORM` `403`) | Storefront host -> `app.tenant_id` (`SHOPPER`); global (`MERCHANT`) | Pre-auth CSRF + Origin + Redis hashed rate limit | Same email isolated across Kitroom & Loomcraft; cross-store verification token `400 INVALID_OR_EXPIRED_TOKEN`; `PLATFORM` signup `403` |
| `/api/v1/auth/login`, `/logout`, `/password/reset-request`, `/password/reset` | `POST` | All 3 pools (no `PLATFORM` email reset) | `SHOPPER` host-bound; `MERCHANT`/`PLATFORM` global | Credentials / reset token + CSRF + rate limit | Cross-pool login `401`, cross-store reset token `400`, Kitroom reset/logout invalidates Kitroom shopper (`authenticated=false`) while Loomcraft's shopper session stays valid (`authenticated=true`); account rate limits tenant-scoped for shoppers |
| `/api/v1/auth/mfa/**` | `POST` | `MERCHANT` / `PLATFORM` | Global | Active session + CSRF + TOTP/recovery + step-up (`regenerate`) | Cross-audience MFA `403 AUDIENCE_MISMATCH`, single-use TOTP step + recovery code enforcement, `10m` clock step-up expiry |
| `/api/v1/auth/workspaces` | `GET` | `MERCHANT` | Pre-workspace discovery via `list_merchant_memberships` | `ROLE_MERCHANT`, `STATE_AUTHENTICATED`, MFA checked | Returns only active `ACTIVE`/`RESTRICTED` memberships; `MFA_ENROLL_REQUIRED` / `MFA_CHALLENGE` blocked `403` |
| `/api/v1/merchant/staff` | `GET` | `MERCHANT` | Required single UUID `X-Tenant-Id` (`MerchantWorkspaceFilter`) | `STAFF_ADMIN` permission | Cross-tenant membership rejected `403 MEMBERSHIP_REQUIRED`; concurrent Kitroom `OWNER` (`200`) vs Loomcraft `CATALOG` (`403`) tabs verified |
| `/api/v1/merchant/staff/{membershipId}` | `PATCH`, `DELETE` | `MERCHANT` | `X-Tenant-Id` | `OWNER` (`STAFF_ADMIN`) + fresh `10m` step-up + `If-Match` | Cross-tenant membership ID `404 NOT_FOUND` with zero Loomcraft mutation; mutual concurrent owner revocation keeps `1` surviving `OWNER`; last-owner `409 LAST_OWNER_CONFLICT` |
| `/api/v1/merchant/staff/invitations`, `/{id}` | `GET`, `POST`, `DELETE` | `MERCHANT` | `X-Tenant-Id` | `STAFF_ADMIN` (`POST`/`DELETE` + step-up MFA) | Cross-tenant invite list `403`, cross-tenant revoke `404`, low-privilege Loomcraft tab invite `403`, `SUSPENDED` member invite/reactivation `403` |
| `/api/v1/merchant/staff/invitations/accept` | `POST` | `MERCHANT` | Optional `X-Tenant-Id` validated against token | `ROLE_MERCHANT`, `STATE_AUTHENTICATED`, verified matching email | Conflicting `X-Tenant-Id` rejected `400 INVALID_TENANT_SELECTION`, wrong email `403`, concurrent accept/revoke atomic, client role/perms ignored |
| `/api/v1/platform/support-grants/**` | `GET`, `POST` | `PLATFORM` | Explicit `targetTenantId` parameter/body | `ROLE_PLATFORM` + MFA + step-up + 4-eyes | Merchant/shopper `403 AUDIENCE_MISMATCH`, self/requester/operator approve `403`, `>60m`/wildcard `*` rejected, concurrent revoke vs access linearized, `SupportGrantGuard` cross-tenant `403 SUPPORT_GRANT_INVALID` + safe null FK |
| `/internal/domains/tls-eligible` | `GET` | Edge TLS oracle (non-OpenAPI) | Domain query param + `resolve_verified_domain` | `X-Internal-Control-Token` (+ optional CIDR), no end-user cookies | Missing `401`, invalid/duplicate control token (`F-02`) `403`, cookies `403`, suspended/pending domain denied, absent from `/v3/api-docs` |
| Audit, Outbox & Provisioning Internal Jobs | Service / Scheduled Worker | `SYSTEM` / Tenant TX | `TenantTransactionExecutor` + `app.tenant_id` | `@RequiresTenantTransaction` / `Propagation.MANDATORY` / `claim_token` | Missing/mismatched tenant context rejected, cross-tenant `OutboxClaim` completion `false`, `SKIP LOCKED` concurrent workers isolated, `ThreadLocal` cleared after success/failure |

---

## 4. Security Findings, Remediations & Negative Controls

### 4.1 Confirmed Findings Resolved in Phase 2D
| ID | Severity | Component | Root Cause | Minimal Fix & Verification |
|---|---|---|---|---|
| `F-01` | Medium | `TenantHostResolver.assertNoClientTenantOverride` | Checked `request.getHeader("X-Tenant-Id")`, inspecting only the first header line; sending `X-Tenant-Id: ""` followed by `X-Tenant-Id: <uuid>` bypassed rejection | Enumerates `request.getHeaders("X-Tenant-Id")` in full (`hasMoreElements()`) and fails closed `403 TENANCY_NOT_RESOLVED` on any occurrence (blank, lowercase, single, duplicate, conflicting); verified in `Milestone1` & `Ingress` live socket HTTP tests (`assertF01TenantOverrideRejected`) |
| `F-02` | Low (Defense-in-Depth) | `TenancySecurityConfigurer.InternalControlAuthFilter.verifyInternalToken` | Checked single `request.getHeader("X-Internal-Control-Token")`; ambiguous duplicate control headers were accepted if the first matched | Enumerates `request.getHeaders("X-Internal-Control-Token")` and rejects wrong/duplicate/conflicting headers with `403 FORBIDDEN` while preserving `401` on missing or blank token; verified in `Ingress` live socket HTTP tests (`assertF02InternalControlTokenRejected`) |

### 4.2 Executed Disposable Negative Controls (`PostgresRlsAndContextIsolationIntegrationTest`)
1. Created disposable unprotected table `public.phase2d_neg_ctrl_unprotected (id uuid, tenant_id uuid)` via `migration_owner` without `ENABLE`/`FORCE RLS` -> `discoverAndVerifyAllTenantRlsTables` reported `rlsEnabled=false, forceRls=false` AND `suite.assertAllTenantTablesForceRlsProtected(...)` failed with `AssertionError`, then dropped cleanly in `finally`.
2. Constructed mutated `TenantDbSnapshot` differing by `membershipVersionSum` -> `suite.assertCoreEntityStateUnchanged(baseline, mutated)` failed with `AssertionError`.
3. Intentionally injected `OutboxHandlingException` during concurrent multi-tenant worker test (`iso.probe.fail`) -> worker transitioned Loomcraft row to `FAILED` retry state, preserved Kitroom's `PUBLISHED` completion, and verified `TenantContextHolder.currentTenantId()` was empty afterward.
4. Intentionally switched `OutboxClaim.tenantId` across Kitroom/Loomcraft -> `completePublished` returned `false` leaving DB state intact.

### 4.3 Residual Threat-Model & Deferred Dependency Boundaries
- PostgreSQL `app.tenant_id` enforces application-level `FORCE RLS` (not independent cryptographic DB isolation against arbitrary SQL if `app_runtime` itself is compromised via SQL injection).
- `STOREFRONT_HOST` internal HMAC (`2m` TTL, `+30s` skew) validates edge host freshness rather than single-use nonces; state-changing routes rely on CSRF, one-time tokens, and rate limits (`Phase 8A+` edge/callback review applies if future routes lack independent idempotency/auth).
- Future administrative `merchant_users` deactivation/suspension must preserve the last-owner invariant via a `shared.security` check before disabling any sole active `OWNER`.
- Frontend workspace switching UI, TanStack Query invalidation (`Phase 9A`), production email/KMS/S3 (`Phase 7D`/`R-07`), full custom-domain DNS verification (`Phase 10C`), billing/entitlement runtime enforcement (`10D`–`10E`), and browser WCAG `3.3.8`/axe checks remain deferred per roadmap.

---

## 5. Local Verification Summary (Pre-Checkpoint)
- **Backend:** `.\mvnw.cmd -B -ntp spotless:check checkstyle:check clean verify` -> **`195/195` tests passed across `24` test suites** (`0` failures, `0` errors, `0` skipped), `0` Spotless/Checkstyle violations, `ModuleArchitectureTests` (12 Modulith modules + ArchUnit) passed, `OpenApiContractSyncTest` passed, CycloneDX BOM `141` components (`apps/backend/target/bom.json`).
- **Frontend & Workspace (`pnpm`):** `peers check`, `format:check`, `typecheck`, `lint`, `test` (**`13/13` Vitest tests across `6` suites**, adding concurrent `Promise.all` header & web-storage prohibition proof in `@commerceos/api-client`), `build`, `openapi:check`, and `audit --audit-level=high` all exited `0`.
- **Reproducibility & Scanners:** Pending final clean-environment copy verification, Gitleaks, Trivy scans, direct `main` push, and remote GitHub Actions (`5/5` CI pass) before remote Milestone I closure.
