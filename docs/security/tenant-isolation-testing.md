# CommerceOS — Tenant Isolation & Adversarial Security Testing Guide

Reusable engineering guide for `TenantIsolationSuite` ([TenantIsolationSuite.java](../../apps/backend/src/test/java/com/commerceos/isolation/TenantIsolationSuite.java)) and mandatory security acceptance rules for Milestone I and Phase 3+ modules.

## 1. Purpose & Harness Architecture

`TenantIsolationSuite` provides composition-based (non-inheritance) adversarial test fixtures running against real **PostgreSQL 16.15** (`app_runtime` runtime role + `migration_owner` Flyway migrations), real **Redis 7.4.12**, live Spring Security chains, live `TenantHostResolver` + HMAC signed ingress, and deterministic clocks/concurrency barriers:

- **`IsolationTestSupport`** ([IsolationTestSupport.java](../../apps/backend/src/test/java/com/commerceos/isolation/IsolationTestSupport.java)) and **`MediaTestContainers`** ([MediaTestContainers.java](../../apps/backend/src/test/java/com/commerceos/isolation/MediaTestContainers.java)):
  - Spawns isolated PostgreSQL/Redis Testcontainers using `01-init-roles.sh`, plus shared JVM-scoped private `pgsty/silo` (`S3`) and `clamav/clamav:1.5.5-debian13-slim` (`clamd`) containers for real-provider media verification.
  - Provides `@TestConfiguration HarnessBeansConfig`: `MutableIsolationClock`, `CapturingAuthEmailBus`, `CapturingInvitationEmailBus`.
  - Resets transient tables deterministically between test methods via `resetAllPhase1And2Tables` and clears test S3 buckets via `clearS3Bucket`.
- **`TenantIsolationSuite`** (`@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})`):
  - **Reference Dual Tenants (`provisionDualTenantScenario`)**: provisions fictional independent stores **Kitroom** (`Tenant A`) and **Loomcraft** (`Tenant B`) with published verified domains, independent OWNERs, asymmetric shared merchant roles (`OWNER` on Kitroom, `CATALOG` on Loomcraft), same-normalized-email shoppers with distinct passwords/sessions, pending/active staff invitations, platform operator requester/approver pair, and approved four-eyes `support_grants`.
  - **Runtime SQL & PID Inspection**: `executeAsAppRuntime(...)`, `queryBackendPid(...)`, and `discoverAndVerifyAllTenantRlsTables(...)`.
  - **Snapshot & Mutation Diffing**: `snapshotTenantState(...)` + `assertCoreEntityStateUnchanged(...)` assert zero unauthorized DB mutations after every rejected cross-tenant request.
  - **Concurrency Barriers**: `runConcurrently(tasks, timeout)` coordinates deterministic `CountDownLatch` races with bounded executor shutdown (zero arbitrary `Thread.sleep` waits).
  - **Secret Leakage Assertions**: `assertNoSensitiveMaterial(payload, ...)` rejects `$argon2id$`, raw passwords, session/CSRF/verification/reset/invitation tokens, TOTP secrets, recovery codes, HMAC keys, and internal control tokens.

## 2. Executing the Adversarial & Full Quality Gates

```powershell
# Run only the Phase 2D + 3A + 3B + 3C + 3D isolation harness suites
cd apps/backend
.\mvnw.cmd -B -ntp test "-Dtest=Milestone1AdversarialIsolationIntegrationTest,PostgresRlsAndContextIsolationIntegrationTest,IngressRedisOutboxAndSecretsIsolationIntegrationTest,CatalogIsolationIntegrationTest,CatalogMediaSecurityIntegrationTest,CatalogRealPublicationIntegrationTest,CatalogCategoryAndCollectionIntegrationTest,CatalogAndStorefrontSearchIntegrationTest,AddonLifecycleAndCustomizationIntegrationTest"

# Full Milestone I+ backend regression (Spotless, Checkstyle, Modulith, ArchUnit, Testcontainers, CycloneDX BOM)
.\mvnw.cmd -B -ntp spotless:check checkstyle:check clean verify
cd ../..

# Frontend package isolation & OpenAPI sync
pnpm format:check && pnpm typecheck && pnpm lint && pnpm test && pnpm build && pnpm openapi:check
```

## 3. Mandatory Phase 3+ Extension Rules

Every new tenant-owned table, API endpoint, private resource, Redis cache namespace, or background outbox/worker job introduced from **Phase 3A onward** **must** include `TenantIsolationSuite` tests satisfying all applicable gates below:

1. **Tenant-Owned APIs & Resources (IDOR Prevention):**
   - Establish authorized Tenant A (`Kitroom`) session/context and execute legitimate Tenant A behavior.
   - Substitute Tenant B (`Loomcraft`) resource ID, `X-Tenant-Id`, signed storefront host, or opaque token.
   - Assert fail-closed `4xx` rejection without revealing cross-tenant resource metadata in RFC 9457 error bodies.
   - Assert Tenant B state (`TenantDbSnapshot`) is unchanged: zero unauthorized reads, writes, session revocations, invitations, or outbox emissions.
   - Assert concurrent multi-tab requests under a shared merchant identity preserve workspace-specific permissions (`SystemRole` + `extra_permissions`) and fail closed on role/permission boundaries.
2. **New Tenant-Owned Tables (PostgreSQL `FORCE RLS`):**
   - Define `tenant_id uuid NOT NULL REFERENCES public.tenants(id)` and composite `UNIQUE (tenant_id, id)` + composite child foreign keys `(tenant_id, parent_id)` wherever parent-child relations exist.
   - Enable `ALTER TABLE ... ENABLE ROW LEVEL SECURITY` and `ALTER TABLE ... FORCE ROW LEVEL SECURITY` scoped to `tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid`.
   - `REVOKE ALL ON TABLE ... FROM PUBLIC`; grant least-privilege operations only to `app_runtime` (zero `DELETE`/`TRUNCATE` unless explicitly approved; `audit_*` remains append-only).
   - Add the new table to `PostgresRlsAndContextIsolationIntegrationTest.TenantRlsTable` (`catalogAuditVerifiesAllNineTenantTablesRlsAndRoleBoundaries` dynamically inspects every `public` table containing `tenant_id` and fails the gate if `ENABLE/FORCE RLS` is missing — currently covering all **26** Milestone I + Phase 3A–3D tenant tables: `attributes`, `attribute_values`, `product_variants`, `variant_attribute_values` [`DELETE` under `FORCE RLS`], `product_images`, `product_attribute_values` [`DELETE`], `categories`, `product_categories` [`DELETE`], `collections`, `collection_products` [`DELETE`], `themes`, `pages`, `page_sections`, `addon_definitions` [zero `DELETE`], and `product_addons` [`DELETE`] + composite tenant FKs).
   - Phase 3A–3D catalog & storefront isolation extensions (`CatalogIsolationIntegrationTest`, `CatalogMediaSecurityIntegrationTest`, `CatalogRealPublicationIntegrationTest`, `CatalogCategoryAndCollectionIntegrationTest`, `CatalogAndStorefrontSearchIntegrationTest`, `AddonLifecycleAndCustomizationIntegrationTest` + `TenantIsolationSuite.snapshotCatalogTenantState` / `assertCatalogEntityStateUnchanged`) verify same-slug/code/attribute/SKU/option-signature/category/collection/add-on-code isolation, cross-tenant ID/cursor/media/component-variant/customization rejection (`400`/`404`/`422`), zero unauthorized DB mutations, `tenants` `FOR UPDATE` canonical lock order, real `pgsty/silo` presigned POST + private bucket `403` isolation, real ClamAV 1.5.5 malware rejection (`EICAR`), TwelveMonkeys EXIF stripping, `X-Tenant-Id` storefront spoofing rejection (`403 TENANCY_NOT_RESOLVED`), tenant-scoped Redis suggestion rate limiting (`429 RATE_LIMIT_EXCEEDED`), and multi-tab shared-merchant permission isolation. See also [media-processing.md](media-processing.md), [catalog-search.md](../architecture/catalog-search.md), and [catalog-customization.md](../architecture/catalog-customization.md).
3. **Background Jobs & Transactional Outbox Handlers:**
   - Execute tenant handlers inside `TenantContextHolder` / `TenantTransactionExecutor`; clear thread-local context in `finally` on both success and failure.
   - Verify outbox `claim_token` fencing rejects stale/cross-tenant `OutboxClaim` completions/retries without mutating target tenant rows.
   - Verify `OutboxScope.TENANT` handlers cannot emit into or process another tenant or `platform_outbox_events`.
4. **Redis Cache & Rate-Limit Keys:**
   - Every tenant-scoped Redis key must embed `tenantId` (or SHA-256 hashed subject including `tenantId`) and explicit audience prefix; raw emails, passwords, tokens, and client IPs must never appear in keys.
   - Deliberately global merchant authentication keys must keep global scope boundaries separated from storefront shopper keys.
5. **Authentication Audiences & Spoofing Defenses:**
   - Enforce strict separation across `SHOPPER`, `MERCHANT`, and `PLATFORM` pools (`Host`/Origin, cookie `__Host-cos_*`, CSRF, verification/reset tokens, MFA step-up `<= 10m`).
   - Storefront routes must reject any client `X-Tenant-Id` header (single, blank, or multi-header). Internal routes under `/internal/**` must stay excluded from OpenAPI and reject duplicate control credentials and end-user cookies.

## 4. Documented Threat-Model Boundaries

- **Transaction-Local GUC Scope:** `set_config('app.tenant_id', :tenantId, true)` + `FORCE ROW LEVEL SECURITY` protects against missing SQL `WHERE tenant_id = ...` predicates and accidental cross-tenant access by application code. It does **not** isolate against arbitrary SQL injection executed directly by a compromised `app_runtime` principal able to overwrite `app.tenant_id`. Parameterized JDBC/jOOQ queries, `@RequiresTenantTransaction`, `TenantTransactionExecutor`, and strict least privilege remain mandatory complementary controls.
- **Pre-Tenant Lookup Functions:** `resolve_verified_domain(text)`, `list_merchant_memberships(uuid)`, and `resolve_staff_invitation(text)` execute with `SECURITY DEFINER` owned by `NOLOGIN rls_lookup_owner` (`search_path = pg_catalog, public`, `PUBLIC` revoked). They are intentionally narrowed to pre-tenant resolution and never substitute for live `MerchantAuthorizationGuard` / `SupportGrantGuard` checks.
- **Internal HMAC Ingress Freshness:** Canonical envelope `STOREFRONT_HOST\nMETHOD\nPATH\nTIMESTAMP\nHOST` bounds proxy header lifetime (`2m` TTL, `+30s` skew) rather than single-use nonces; state-changing endpoints rely on independent CSRF tokens, opaque single-use tokens, idempotency keys, and rate limits. Future signed internal callbacks that lack independent auth/idempotency must evaluate single-use replay defenses (`Phase 8A+`).
