# CommerceOS — Phase 10C Report (Custom Domains, DNS Proof & Routing)

Last updated: `2026-12-31` | Scope: **Phase `10C.1`–`10C.5` Complete** (`10C.5` pending remote CI confirmation) — `10C.6` (final regression & persistent DB upgrade) and Phase `10D` remain **deferred / not started**.

Starting baseline: Phase `10B` closure commit **`b404cfa13d213afb6c096711621417fd14df13d4`** (remote CI **`52746300489`**, **`5/5` passed**; `754/754` backend across `143` suites; `448/448` Vitest across `102` files; persistent Compose PostgreSQL **`V064`**, `64/64` applied, `0` failed, **`81` `FORCE RLS` tables**).

> Persistent Compose PostgreSQL stays untouched at **`V064`** (`064|64|0`, `81` `FORCE RLS` tables) throughout `10C.1`–`10C.5`. `V065` and `V066` are verified strictly on disposable Testcontainers PostgreSQL instances.

## Checkpoint Matrix

| Checkpoint | Scope                                                                              | Commit | Remote CI | Status / Marker                                 |
| ---------- | ---------------------------------------------------------------------------------- | ------ | --------- | ----------------------------------------------- |
| **10C.1**  | Custom domain persistence (`V065`), normalization policy & merchant lifecycle APIs | `1368794` + `e1a224d` + `762a9d3` + `98ab401` | `52912057165` (`5/5`) | `PHASE_10C1_DOMAIN_LIFECYCLE_FOUNDATION_VERIFIED` |
| **10C.2**  | DNS TXT ownership proof, bounded resolver, challenge rotation & takeover defense   | `a0cfdebd830a86c85437a62cb48215dcdf280dd4` | `52917024914` (`5/5`) | `PHASE_10C2_DNS_OWNERSHIP_VERIFICATION_OK` |
| **10C.3**  | Host routing eligibility, secure disconnect & multi-instance cache invalidation    | `56f9dc2f25fa3c421c2399d3751f9b2a33f2fb02` | `52922539337` (`5/5`) | `LIVE_10C3_CUSTOM_DOMAIN_ROUTING_DISCONNECTION_OK` |
| **10C.4**  | Caddy on-demand TLS oracle, version-/host-bound readiness & edge hardening         | `08142b7d2d5055139070e8018f3f8eee4a007254` | `52928897101` (`5/5`) | `LIVE_10C4_ON_DEMAND_TLS_ELIGIBILITY_OK` |
| **10C.5**  | Merchant domain management dashboard & ADR-012 recovery boundary                   | Pending | Pending | `LIVE_10C5_MERCHANT_DOMAIN_MANAGEMENT_OK` |

---

## Existing Capability Reuse Matrix (`10C.1`–`10C.3`)

| Capability                          | Existing Implementation                                                                                       | Phase 10C Extension                                                                                        | Schema Impact                          |
| ----------------------------------- | ------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------- | -------------------------------------- |
| Domain registry & uniqueness        | `V005` `public.tenant_domains` (`uk_tenant_domains_host`, `uk_tenant_domains_primary_verified`)               | `V065` additive lifecycle, challenge, routing, version & audit attribution columns + CHECK constraints     | `V065` (zero new tables, `81` `FORCE RLS`) |
| Permanent subdomain reservation     | `V005` `public.reserved_subdomains` (`ADR-012`) + `SubdomainPolicy`                                           | Preserved intact; merchant API marks `SUBDOMAIN` as `permanent=true, removable=false`                      | None                                   |
| Hostname canonicalization           | `HostnameNormalizer` (`normalizeDomainName`, `normalizeRequestHostHeader`)                                    | Added `normalizeCustomDomainInput` (single trailing dot, Unicode/bidi/homoglyph checks) + `CustomDomainPolicy` | None                                   |
| Pre-tenant domain lookup            | `V008` `public.resolve_verified_domain(p_host)` (`SECURITY DEFINER`, `rls_lookup_owner`)                      | Preserved in `10C.1`; routing eligibility extended in `10C.3`                                              | None in `10C.1`                        |
| Domain lifecycle & authz            | `TenantProvisioningService`, `MerchantAuthorizationGuard`, `StepUpVerifier`, `AuditRecorder`                  | Added `MerchantDomainDtos`, `MerchantDomainService`, `MerchantDomainController` (`/api/v1/merchant/domains`) | None                                   |
| Entitlement boundary                | `FailClosedEntitlementChecker` (`custom_domain_enabled` seeded in `V006`)                                     | Preserved untouched (`403` `BLOCKED_BY_PENDING_PHASE_10E` on registration; `GET` reports gate honestly)    | None                                   |
| Rate limiting (`10C.2`)             | `RedisPublicRateLimiter`                                                                                      | Reused in `10C.2` for verification/rotation limits                                                         | None                                   |
| Host routing & invalidation (`10C.3`) | `TenantHostResolver`, `SignedHostVerificationService`, `StorefrontCacheService`, `OutboxPublisher`           | Extended in `10C.3` (no parallel resolver or cache)                                                        | None                                   |
| TLS `ask` edge boundary (`10C.4`)   | `InternalTlsController` (`/internal/domains/tls-eligible`), `Caddyfile`                                       | Untouched — deferred to `10C.4`                                                                            | None                                   |

---

## 10C.1 — Custom Domain Lifecycle & Ownership Foundation (`PHASE_10C1_DOMAIN_LIFECYCLE_FOUNDATION_VERIFIED`)

### Implemented Changes

- **Migration (`V065__custom_domain_lifecycle.sql`, pure LF; `V001`–`V064` untouched; persistent Compose DB stays `V064`):**
  - Added additive columns on `public.tenant_domains`: `version`, `challenge_generation`, `challenge_expires_at`, `challenge_rotated_at`, `verification_attempts`, `last_verification_error_code`, `last_verified_check_at`, `routing_enabled`, `disconnected_at`, `disconnect_reason`, `created_by_user_id`, `updated_by_user_id`, `disconnected_by_user_id`.
  - Added DB CHECK constraints enforcing `version >= 1`, `challenge_generation >= 0`, `verification_attempts >= 0`, lowercase hex SHA-256 `challenge_hash`, `routing_enabled => status = 'VERIFIED'`, and `status = 'DISCONNECTED' => NOT primary_flag AND NOT routing_enabled AND tls_status <> 'ACTIVE'`.
  - Backfilled `challenge_generation = 1` for existing pending custom domains and `routing_enabled = true` strictly for verified `SUBDOMAIN` rows and `CUSTOM` rows with `tls_status = 'ACTIVE'`.
  - Added `idx_tenant_domains_tenant_created` and partial `idx_tenant_domains_routing_active`. Zero new tables (`81` `FORCE RLS` tables preserved), zero `DELETE`/`TRUNCATE` grants to `app_runtime`.
- **Canonical normalization & protected namespaces (`HostnameNormalizer`, `CustomDomainPolicy`, `TenancyProperties`, `TenancyStartupValidator`):**
  - Added `HostnameNormalizer.normalizeCustomDomainInput` supporting case-folding, outer trim, at most one trailing ASCII dot, NFC + IDNA STD3 ASCII conversion, and strict rejection of URLs/schemes/paths/queries/fragments/userinfo/ports/wildcards/IPs/control chars/zero-width/bidi/confusable dots/mixed Latin+Cyrillic+Greek scripts. Kept `normalizeRequestHostHeader` strict against trailing dots.
  - Added `CustomDomainPolicy` blocking `baseDomain` / `*.baseDomain`, loopback/internal suffixes (`localhost`, `localdomain`, `internal`, `home.arpa`, `invalid`, `arpa`), control-plane portal origins (`merchantPortalOrigin` and `commerceos.auth.trusted-origins.{merchant,platform}`), and configuration-driven `protectedCustomDomains`.
  - Extended `TenancyProperties` (with backward-compatible constructors) for `protectedCustomDomains`, `domainChallengeTtl` (default `72h`, validated `<= 7d`), `maxDomainVerifyAttemptsPerWindow` (default `10`), and `domainVerifyRateLimitWindow` (default `15m`).
- **Merchant lifecycle APIs (`MerchantDomainDtos`, `MerchantDomainService`, `MerchantDomainController`, `TenancySecurityConfigurer`):**
  - `GET /api/v1/merchant/domains` — `STORE_SETTINGS_MANAGE` (`OWNER`), `Cache-Control: no-store`, returns permanent platform subdomain (`permanent=true, removable=false`), tenant domains (never exposing `challenge_hash` or tokens), and honest `customDomainEntitlementStatus` (`BLOCKED_BY_PENDING_PHASE_10E` under default `FailClosedEntitlementChecker`).
  - `GET /api/v1/merchant/domains/{domainId}` — tenant-scoped (`404` on unknown or cross-tenant domain IDs), `ETag: "<version>"`, `no-store`.
  - `POST /api/v1/merchant/domains` — `OWNER` + fresh MFA step-up (`StepUpVerifier`), strict DTO rejecting privileged unknown fields (`400 MALFORMED_REQUEST`), `FailClosedEntitlementChecker` preserved (`custom_domain_enabled` feature + quota checks), atomic global uniqueness (`409 CONFLICT` with zero tenant disclosure), domain-separated SHA-256 digest (`commerceos:domain-txt-proof:v1:{tenantId}:{domainId}:{host}:{generation}:{token}`), `routing_enabled=false`, one-time plaintext token return, and `CUSTOM_DOMAIN_REGISTERED` tenant audit log with zero raw token.
  - Updated `TenantProvisioningService.registerCustomDomain` to reuse `CustomDomainPolicy`, `updateDomainTlsStatus` to manage `routing_enabled`, and `disconnectDomain` to clear `routing_enabled` and `challenge_hash` while stamping `disconnected_at`.
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*`, exported `RegisterCustomDomainRequest`, `RegisteredCustomDomainResponse`, `TenantDomainListResponse`, and `TenantDomainResponse`.

### Acceptance Evidence (`10C1-01`–`10C1-20`)

| IDs                | Verification                                                                                              | Result |
| ------------------ | --------------------------------------------------------------------------------------------------------- | ------ |
| `10C1-01`–`06`     | `CustomDomainPolicyUnitTests` + `TenancyPolicyAndHmacUnitTests`                                           | `PASS` |
| `10C1-07`–`09`     | `MerchantCustomDomainLifecycleIntegrationTests.populatedV064ToV065Upgrade...` + `PostgresRolesAndFlywayIntegrationTest` (`V001`–`V065`, `81` `FORCE RLS`, no `DELETE`/`TRUNCATE`) | `PASS` |
| `10C1-10`–`19`     | `MerchantCustomDomainLifecycleIntegrationTests` (`3/3`), `TenancyEndToEndIntegrationTests`, `TenantRlsAndPoolReuseIntegrationTest` (`3/3`) | `PASS` |
| `10C1-20`          | `ModuleArchitectureTests`, `OpenApiContractSyncTest`, Spotless (`953` Java + `8` format files), Checkstyle (`0` violations) | `PASS` |
| Targeted suite total | **`30/30` tests across `7` suites** + `MerchantCustomDomainLifecycleIntegrationTests` `3/3` + `OpenApiContractSyncTest` `1/1` | `PASS` |

- **Preserved external / Phase 10E gates:** `FailClosedEntitlementChecker` untouched (`BLOCKED_BY_PENDING_PHASE_10E`), `ADR-017` Option B unchanged, persistent Compose PostgreSQL preserved at `V064`, zero real DNS/TLS/cloud/domain actions executed.
- **Remote CI verification:** Commits `1368794` + `e1a224d` (Gitleaks test password cleanup) + `762a9d3` (upgrade test count assertions) + `98ab401` (`js-yaml@4.3.3` override for `GHSA-2xrw-5p2q-h55j`), GitHub Actions run **`52912057165`** (**`5/5` passed**: Hygiene, OpenAPI, Backend `761/761`, Frontend, SCA/SBOM/Container `0` high/critical; `3 low | 5 moderate`).

---

## 10C.2 — DNS Ownership Verification & Takeover Protection (`PHASE_10C2_DNS_OWNERSHIP_VERIFICATION_OK`)

### Implemented Changes

- **Zero new migration:** Reuses `V065` columns on `public.tenant_domains` (`challenge_generation`, `challenge_expires_at`, `challenge_rotated_at`, `verification_attempts`, `last_verification_error_code`, `last_verified_check_at`, `routing_enabled`, `version`, `updated_by_user_id`). Persistent Compose PostgreSQL remains untouched at `V064`.
- **Injectable bounded DNS TXT resolver (`DnsTxtResolverPort`, `JndiDnsTxtResolverAdapter`):**
  - Pure-Java JNDI `DnsContextFactory` implementation (zero shell execution, zero HTTP ownership proof).
  - Explicit bounded timeouts (`2000ms` initial, `1` retry), bounded record count (`<= 32`), bounded record length (`<= 512`), RFC 1035 multi-chunk TXT string concatenation and escape unquoting, safe error classification (`NOT_FOUND`, `TIMEOUT`, `SERVFAIL`, `UNAVAILABLE`), and zero raw untrusted DNS content logging.
- **Challenge rotation & out-of-transaction verification (`MerchantDomainService`, `MerchantDomainController`, `TenancyJdbcRepository`, `MerchantDomainDtos`):**
  - `POST /api/v1/merchant/domains/{domainId}/challenge/rotate` — `OWNER` (`STORE_SETTINGS_MANAGE`), fresh MFA step-up, strong numeric `If-Match`, `PublicRateLimiter` (`FAIL_CLOSED`), `FailClosedEntitlementChecker` preserved, monotonic `challenge_generation` increment, fresh domain-separated token/digest, `CUSTOM_DOMAIN_CHALLENGE_ROTATED` audit (zero raw token).
  - `POST /api/v1/merchant/domains/{domainId}/verify` — executes a 3-phase flow: (1) short pre-check TX with `FOR SHARE` authorization, `If-Match`, expiry & idempotency check; (2) bounded DNS TXT lookup strictly **outside** any DB transaction or lock; (3) short authoritative `FOR UPDATE` re-check TX rejecting concurrent rotation or disconnect (`409 CONFLICT`), clearing `challenge_hash = NULL`, keeping `routing_enabled = false` & `tls_status = PENDING` (DNS proof alone never routes publicly), and committing attempt count + error code + audit even on verification failure (`422` / `503` / `409`).
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*`, exported `DomainVerificationResponse`.

### Acceptance Evidence (`10C2-01`–`10C2-20`)

| IDs            | Verification                                                                                                      | Result |
| -------------- | ----------------------------------------------------------------------------------------------------------------- | ------ |
| `10C2-01`–`02` | `DnsTxtResolverUnitTests` (`2/2`)                                                                                 | `PASS` |
| `10C2-03`–`19` | `MerchantDomainDnsVerificationIntegrationTests` (`3/3`: out-of-TX check, multi-TXT, idempotency, rotation, stale TXT takeover, concurrent rotation/disconnect, expiry, Redis rate limit `429`, fail-closed `403`, `412`), `MerchantCustomDomainLifecycleIntegrationTests` (`3/3`) | `PASS` |
| `10C2-20`      | `ModuleArchitectureTests` (`2/2`), `CustomDomainPolicyUnitTests` (`4/4`), `OpenApiContractSyncTest` (`1/1`), Spotless (`957` Java + `8` format files), Checkstyle (`0` violations) | `PASS` |
| Note           | Synthetic deterministic fake resolver used for unit/integration proof; **real public DNS verification NOT claimed** | Honest boundary |
- **Remote CI verification:** Commit `a0cfdebd830a86c85437a62cb48215dcdf280dd4`, GitHub Actions run **`52917024914`** (**`5/5` passed**: Hygiene, OpenAPI, Backend, Frontend, SCA/SBOM/Container).

---

## 10C.3 — Custom Host Routing, Secure Disconnection & Multi-Instance Invalidation (`LIVE_10C3_CUSTOM_DOMAIN_ROUTING_DISCONNECTION_OK`)

### Implemented Changes

- **Migration (`V066__resolve_verified_domain_routing_enabled.sql`, pure LF; `V001`–`V065` untouched; persistent Compose DB stays `V064`):**
  - Updated `public.resolve_verified_domain(p_host text)` (owned by `rls_lookup_owner`, `SECURITY DEFINER`, `SET search_path = pg_catalog, public`, `REVOKE ALL FROM PUBLIC`, `GRANT EXECUTE TO app_runtime`) to expose `routing_enabled boolean`. Zero new tables (`81` `FORCE RLS` preserved).
- **Authoritative host routing (`TenantModels`, `TenancyJdbcRepository`, `TenantHostResolver` — zero parallel resolver):**
  - `TenantHostResolver.validateEligibilityOrThrow` now denies `DomainType.CUSTOM` rows unless `routing_enabled = true` — guaranteeing DNS verification alone never routes publicly even when `requireTlsActive=false`.
  - Queries PostgreSQL `resolve_verified_domain` directly on every request (zero long-lived positive host cache), so disconnection, suspension, or archival stops routing immediately even during Redis outage or delayed outbox delivery.
- **Atomic merchant disconnect (`MerchantDomainDtos`, `MerchantDomainService`, `MerchantDomainController`, `TenancyJdbcRepository`):**
  - `POST /api/v1/merchant/domains/{domainId}/disconnect` — `OWNER` (`STORE_SETTINGS_MANAGE`), fresh MFA step-up, strong numeric `If-Match`, intentionally **not** gated by `FailClosedEntitlementChecker` so merchants can always revoke custom hosts.
  - Rejects `SUBDOMAIN` (`409`, preserving `ADR-012`), idempotent on already-`DISCONNECTED`, atomically sets `DISCONNECTED` / `REVOKED` / `primary_flag=false` / `routing_enabled=false` / `challenge_hash=NULL` / `challenge_expires_at=NULL`, restores `primary_flag=true` on the permanent `SUBDOMAIN` if needed, preserves orders/content/audit history, records `CUSTOM_DOMAIN_DISCONNECTED`, enqueues `DOMAIN_ROUTING_INVALIDATED`, and fires `afterCommit` best-effort Redis invalidation.
- **Host-scoped monotonic Redis invalidation (`DomainRoutingCacheService`, `DomainRoutingInvalidationOutboxHandler`):**
  - Keys `cos:dom:v1:host:{sha256(host)}:{fence,entry,rev}` with atomic Lua compare-and-set fencing (zero `FLUSHDB`/`FLUSHALL`/global key scans), idempotent on duplicate/out-of-order outbox delivery, retryable `OutboxHandlingException` (`terminal=false`) on Redis outage.
- **TLS `ask` boundary (`10C.4`):** `InternalTlsController` (`/internal/domains/tls-eligible`) remains untouched and denies `PENDING`/`DISCONNECTED`/`REVOKED`/suspended/archived hosts. Zero real ACME/TLS/DNS/cloud actions executed.
- **OpenAPI & SDK:** Regenerated `packages/api-client/openapi/openapi.json` and `src/generated/*`, exported `DisconnectCustomDomainRequest` and `DisconnectDomainResponse`.

### Acceptance Evidence (`10C3-01`–`10C3-26`)

| Verification | Details | Result |
| --- | --- | --- |
| Backend suites (`8` suites) | `ModuleArchitectureTests`, `MerchantDomainRoutingAndDisconnectIntegrationTests`, `MerchantDomainDnsVerificationIntegrationTests`, `MerchantCustomDomainLifecycleIntegrationTests`, `TenancyEndToEndIntegrationTests`, `TenantRlsAndPoolReuseIntegrationTest`, `PostgresRolesAndFlywayIntegrationTest` (`V001`–`V066`), `PopulatedV042ToV043UpgradeIntegrationTest` (`66` migrations, `81` `FORCE RLS`) — **`28/28` passed**, Spotless (`960` Java + `8` format files), Checkstyle `0` violations | `PASS` |
| Live dual-instance acceptance | `apps/merchant-dashboard/e2e/verify-10c3.mjs` → `docs/evidence/phase-10c/verify-10c3-results.json`: **`LIVE_10C3_CUSTOM_DOMAIN_ROUTING_DISCONNECTION_OK`** across 2 Next.js storefront instances (`:3125` & `:3126`), packaged JAR (`191` CycloneDX components), worker outbox (`DOMAIN_ROUTING_INVALIDATED` `PUBLISHED = 1`), disposable PG, host-only cookies, spoof rejection, persistent Compose DB untouched at **`064|64|0`** | `PASS` |
| Workspace gates | Prettier clean, `6/6` typecheck, `0/0` ESLint, `@commerceos/api-client` build clean, `git diff --check` clean | `PASS` |
| Honest external limits | Synthetic test hostnames only (`.example` / `.local`); **real public DNS, real ACME/TLS certs, and Caddy `ask` edge remain deferred to `10C.4`+** | Boundary preserved |

- **Remote CI verification:** Commit `56f9dc2f25fa3c421c2399d3751f9b2a33f2fb02`, GitHub Actions run **`52922539337`** (**`5/5` passed**: Hygiene, OpenAPI, Backend `768/768`, Frontend, SCA/SBOM/Container).

---

## 10C.4 — Caddy On-Demand TLS, Certificate Eligibility & Edge Hardening (`LIVE_10C4_ON_DEMAND_TLS_ELIGIBILITY_OK`)

### Implemented Changes

- **Zero new migration:** Reuses `V065` / `V066` columns on `public.tenant_domains` (`status`, `tls_status`, `routing_enabled`, `version`, `normalized_host`). Persistent Compose PostgreSQL stays untouched at `V064`.
- **Hardened internal TLS eligibility oracle & version-/host-bound lifecycle (`InternalTlsService`, `InternalTlsController`, `TenancySecurityConfigurer`, `TenancyJdbcRepository`, `CustomDomainPolicy`, `TenantProvisioningService`):**
  - `GET /internal/domains/tls-eligible` (`@Hidden`, `ROLE_INTERNAL_CONTROL` via `X-Internal-Control-Token`, rejects end-user cookies, `Cache-Control: no-store, private`): enforces non-allocating fixed-window rate guard (`tls-ask-max-requests-per-minute`, default `120`, `429 Retry-After: 60`), strict hostname normalization (`400 INVALID_HOSTNAME`), `CustomDomainPolicy.isProtectedOrPlatformHost` (`403 PROTECTED_HOST` blocking apex `baseDomain`, control-plane portal origins, `protectedCustomDomains`, `.internal`/`.localdomain`/`.invalid`/`.home.arpa`/`.arpa`), fail-closed `DataAccessException` handling (`503 UNAVAILABLE`), `resolve_verified_domain` (`404 DOMAIN_NOT_VERIFIED`), tenant status `ACTIVE|RESTRICTED` (`403 TENANT_INELIGIBLE`), `tls_status != REVOKED` (`403 TLS_REVOKED`), and optional `requireRoutingTargetBeforeTls` DNS gate. Allows `storefront_published=false` and `tls_status=PENDING|PROVISIONING|FAILED|ACTIVE` so cert bootstrap avoids circularity without activating `routing_enabled`.
  - `POST /internal/domains/tls-status` (`@Hidden`, `ROLE_INTERNAL_CONTROL`, tenant locked before domain): strictly binds updates to `domainId`, `normalizedHost`, `expectedVersion`, and `status='VERIFIED'`, rejecting `PENDING` regressions (`400`), stale replays / delayed activation after disconnect, suspension, archival, or host reassociation (`409`). Enables `routing_enabled=true` on `CUSTOM` strictly when `tls_status=ACTIVE`, disables it on `FAILED`/`REVOKED`, enqueues `DOMAIN_ROUTING_INVALIDATED` + `afterCommit` Redis fenced invalidation, and writes `TENANT_DOMAIN_TLS_STATUS_UPDATED` tenant audit log.
  - Low-cardinality Micrometer counters (`commerceos.tenancy.tls.eligibility`, `commerceos.tenancy.tls.status_update`) tagged strictly with bounded `outcome`/`reason`/`status` — **zero raw hostnames, tenant IDs, or client IPs**.
- **Bounded config-driven routing-target DNS check (`DnsRoutingTargetResolverPort`, `JndiDnsRoutingTargetResolverAdapter`, `GET /internal/domains/routing-target`):** pure-Java JNDI `CNAME`/`A`/`AAAA` lookup (`2000ms` timeout, `1` retry, `<= 16` records/type, zero shell commands, zero outbound HTTP, zero invented prod IPs — returns `NOT_CONFIGURED` cleanly when `routing-target-cname`/`routing-target-ips` are unset).
- **Edge / Caddy hardening (`infrastructure/deployment/Caddyfile`, `.env.prod.example`, `application.yml`, `TenancyProperties`, `TenancyStartupValidator`):** added `admin off`, stripped `Authorization` & client `X-Internal-Control-Token` on loopback `:8082` ask shim, added `dial_timeout 3s` / `response_header_timeout 5s`, documented optional `COMMERCEOS_TENANCY_TRUSTED_INTERNAL_CIDRS`, `TLS_ASK_MAX_PER_MIN`, `ROUTING_TARGET_CNAME`, and `ROUTING_TARGET_IPS` placeholders (blank/commented).
- **Honest CA & Security Boundaries:** Disconnecting a custom domain immediately disables routing and blocks future Caddy `ask` approvals in PostgreSQL (`DISCONNECTED`/`REVOKED`), **but does NOT automatically submit a revocation request to an external ACME CA** — previously issued public certificates remain valid at the CA until natural expiry unless manually revoked via CA operations. `CADDY-CVE` (`caddy:2.11.9-alpine` `22 HIGH` Go `stdlib v1.27.3` CVEs; patch target Go `1.27.5`) remains tracked and unwaived. `FailClosedEntitlementChecker` remains untouched on merchant `register`/`rotate`/`verify`.

### Acceptance Evidence (`10C4-01`–`10C4-24`)

| Verification | Details | Result |
| --- | --- | --- |
| Backend suites (`9` suites) | `InternalTlsUnitTests` (`4/4`), `InternalTlsLifecycleIntegrationTests` (`1/1`), `OpenApiContractSyncTest` (`1/1`), plus `TenancyServletHttpIntegrationTest`, `TenancyEndToEndIntegrationTests`, `MerchantDomainRoutingAndDisconnectIntegrationTests`, `TenancyPolicyAndHmacUnitTests`, `CustomDomainPolicyUnitTests`, `ModuleArchitectureTests` (`27/27` passed total), Spotless (`965` Java + `8` format files), Checkstyle `0` violations, CycloneDX `191` components | `PASS` |
| Live Caddy on-demand TLS | `apps/merchant-dashboard/e2e/verify-10c4.mjs` → `docs/evidence/phase-10c/verify-10c4-results.json`: **`LIVE_10C4_ON_DEMAND_TLS_ELIGIBILITY_OK`** (`caddy:2.11.9-alpine` ephemeral local CA, zero prod ACME, zero host trust-store change; verified custom & subdomain handshakes `authorized: true`; pending/disconnected/suspended denied; `ask` leaves `PENDING|false`; version-/host-bound `tls-status` & delayed-activation `409`; persistent Compose DB untouched at **`064|64|0`**) | `PASS` |
| Config hygiene | `caddy validate` clean on `Caddyfile` and `Caddyfile.rehearsal` | `PASS` |
| OpenAPI drift | Public `/v3/api-docs` excludes all `/internal/**` routes (`OpenApiContractSyncTest` `1/1`); zero drift | `PASS` |

- **Remote CI verification:** Commit `08142b7d2d5055139070e8018f3f8eee4a007254`, GitHub Actions run **`52928897101`** (**`5/5` passed**: Hygiene, OpenAPI, Backend, Frontend, SCA/SBOM/Container).

---

## 10C.5 — Merchant Domain Management Dashboard & ADR-012 Recovery (`LIVE_10C5_MERCHANT_DOMAIN_MANAGEMENT_OK`)

### Implemented Changes

- **Routing, navigation, permissions & tenant-scoped query keys (`routes.ts`, `nav-config.ts`, `permissions.ts`, `query-keys.ts`, `AppRouter.tsx`, `SettingsPage.tsx`):**
  - Added lazy-loaded `/domains` (`DomainsPage-B3AP0WyB.js`, `25.49 kB` / `7.91 kB` gzip) plus `/merchant/domains` redirect alias and `Domains` shortcut in `SettingsPage`.
  - Protected via `RequireRoutePermission` (`STORE_SETTINGS_MANAGE` + `ownerOnly: true`), matching `MerchantDomainController` / `MerchantDomainService`.
  - Added `merchantQueryKeys.tenant(tenantId).domains()` so workspace switching & logout cancel/purge domain state automatically.
- **Feature module (`apps/merchant-dashboard/src/features/domains/`):**
  - `api/domains-api.ts`: typed client wrappers reusing generated `@commerceos/api-client` DTOs (`GET`, `POST`, `POST /challenge/rotate`, `POST /verify`, `POST /disconnect` with `If-Match`).
  - `validation/domain-validation.ts`: hostname normalization preview & UX validation, distinct server-derived lifecycle stages (`PERMANENT_SUBDOMAIN`, `OWNERSHIP_PENDING`, `CERT_PENDING`, `CERT_FAILED`, `CERT_REVOKED`, `CONNECTED`, `DISCONNECTED`), verification error explanations, and safe clipboard helper.
  - `hooks/useDomainStepUp.ts`: retries once through reusable MFA step-up dialog on `err.kind === "MFA_STEP_UP_REQUIRED"` with workspace-scope guards.
  - `components/DnsChallengePanel.tsx`: transient **in-memory-only** one-time DNS TXT token panel (never persisted in `localStorage`/`sessionStorage`) with accessible copy buttons and `aria-live` status updates.
  - `components/AddCustomDomainForm.tsx`: normalized hostname preview, honest `BLOCKED_BY_PENDING_PHASE_10E` gate banner (disables new registrations without inventing bypasses).
  - `components/SubdomainRecoveryCard.tsx`: honest `ADR-012` permanent-subdomain protection and offline platform-operations recovery guidance (zero ID document uploads, zero fake KYC approvals, zero simulated Phase `10F` admin console).
  - `pages/DomainsPage.tsx`: responsive domain cards, permanent non-removable subdomain card, verify/rotate actions with `Retry-After` cooldown countdown, disconnect `<Dialog>` with optional reason (explicitly available while `BLOCKED_BY_PENDING_PHASE_10E`), honest notice that manual primary-domain switching is not exposed by the backend REST API yet, honest note that disconnection does not auto-revoke external CA certificates, and `key={tenantId}` reset on workspace switches.
- **Visual polish from screenshot inspection:** Aligned `Add custom domain` button flush with the hostname input on desktop, and switched `SubdomainRecoveryCard` permanent-subdomain wrap to `[overflow-wrap:anywhere]` so mobile avoids awkward mid-word breaks.

### Acceptance Evidence (`10C5-01`–`10C5-25`)

| Verification | Details | Result |
| --- | --- | --- |
| Vitest unit/component | `merchant-domains-10c5.test.tsx` (`5/5`), `page-editor-10b3.test.tsx` (`3/3`), plus `42` passing existing merchant suites (`192` total) | `PASS` |
| Live E2E, axe & responsive | `apps/merchant-dashboard/e2e/verify-10c5.mjs` → `docs/evidence/phase-10c/verify-10c5-results.json`: **`LIVE_10C5_MERCHANT_DOMAIN_MANAGEMENT_OK`** (`0` axe violations across all 5 WCAG tags desktop `1440` & mobile `390`, `0px` horizontal overflow across `320/360/390/768/1024/1280/1440/1920`, zero `localStorage`/`sessionStorage` writes, disconnect restores primary subdomain under `BLOCKED_BY_PENDING_PHASE_10E`, workspace switch clears state, `MANAGER` denied with `Permission required`, persistent DB untouched at **`064|64|0`**) | `PASS` |
| Screenshots visually inspected | `10c5-domains-desktop-1440.png`, `10c5-domains-mobile-390.png`, `10c5-domains-disconnect-dialog.png` | `PASS` |
