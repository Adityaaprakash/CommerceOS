# CommerceOS — Phase 10C Report (Custom Domains, DNS Proof & Routing)

Last updated: `2027-01-01` | Scope: **Phase `10C.1`–`10C.6` Engineering Complete** (pending final `10C.6` remote CI verification) — Phase `10D` remains **not started**.

Starting baseline: Phase `10B` closure commit **`b404cfa13d213afb6c096711621417fd14df13d4`** (remote CI **`52746300489`**, **`5/5` passed**; `754/754` backend across `143` suites; `448/448` Vitest across `102` files; persistent Compose PostgreSQL **`V064`**, `64/64` applied, `0` failed, **`81` `FORCE RLS` tables**).

> Throughout `10C.1`–`10C.5`, persistent Compose PostgreSQL remained untouched at **`V064`** (`064|64|0`, `81` `FORCE RLS` tables). During **`10C.6`**, after backup (`SHA-256` verified) and clean disposable `postgres:16.15-alpine` restore verification, persistent Compose PostgreSQL was upgraded to **`V066`** (`066|66|0`, `81` `FORCE RLS` tables, `V001`–`V064` checksum MD5 unchanged).

## Checkpoint Matrix

| Checkpoint | Scope                                                                              | Commit                                      | Remote CI             | Status / Marker                                     |
| ---------- | ---------------------------------------------------------------------------------- | ------------------------------------------- | --------------------- | --------------------------------------------------- |
| **10C.1**  | Custom domain persistence (`V065`), normalization policy & merchant lifecycle APIs | `1368794` + `e1a224d` + `762a9d3` + `98ab401` | `52912057165` (`5/5`) | `PHASE_10C1_DOMAIN_LIFECYCLE_FOUNDATION_VERIFIED`   |
| **10C.2**  | DNS TXT ownership proof, bounded resolver, challenge rotation & takeover defense   | `a0cfdebd830a86c85437a62cb48215dcdf280dd4`  | `52917024914` (`5/5`) | `PHASE_10C2_DNS_OWNERSHIP_VERIFICATION_OK`          |
| **10C.3**  | Host routing eligibility, secure disconnect & multi-instance cache invalidation    | `56f9dc2f25fa3c421c2399d3751f9b2a33f2fb02`  | `52922539337` (`5/5`) | `LIVE_10C3_CUSTOM_DOMAIN_ROUTING_DISCONNECTION_OK`  |
| **10C.4**  | Caddy on-demand TLS oracle, version-/host-bound readiness & edge hardening         | `08142b7d2d5055139070e8018f3f8eee4a007254`  | `52928897101` (`5/5`) | `LIVE_10C4_ON_DEMAND_TLS_ELIGIBILITY_OK`            |
| **10C.5**  | Merchant domain management dashboard & ADR-012 recovery boundary                   | `f0079e5662298caf472e29b3bd979fe4bfcba9f0`  | `52933048443` (`5/5`) | `LIVE_10C5_MERCHANT_DOMAIN_MANAGEMENT_OK`           |
| **10C.6**  | Integrated acceptance, regression, `V064→V066` DB upgrade & operations runbook     | Pending push                                | Pending CI            | `LIVE_10C6_CUSTOM_DOMAIN_TLS_CLOSURE_OK`            |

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

- **Remote CI verification:** Commit `f0079e5662298caf472e29b3bd979fe4bfcba9f0`, GitHub Actions run **`52933048443`** (**`5/5` passed**: Hygiene, OpenAPI, Backend, Frontend, SCA/SBOM/Container).

---

## 10C.6 — Integrated Acceptance, Regression, Persistent DB Upgrade & Closure (`LIVE_10C6_CUSTOM_DOMAIN_TLS_CLOSURE_OK`)

### Golden Journeys (`A–P`)

| ID  | Journey                                                                                      | Primary Evidence                                                                                      | Status                                  |
| --- | -------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------- | --------------------------------------- |
| `A` | Permanent platform subdomain stays reserved, non-removable & routable                        | `verify-10c5.mjs`, `verify-10c6.mjs` (`permanent_subdomain_ui_and_10e_gate`), `resolve_verified_domain` | `PASS`                                  |
| `B` | Merchant self-serve custom-domain registration under default `FailClosedEntitlementChecker` | `verify-10c6.mjs` (`403` `BLOCKED_BY_PENDING_PHASE_10E`), `AddCustomDomainForm` gate banner            | `BLOCKED_BY_PENDING_PHASE_10E`          |
| `C` | Canonical hostname normalization, homoglyph/IDN & protected-namespace blocking               | `CustomDomainPolicyUnitTests`, `InternalTlsUnitTests` (`localhost` `400`, `api.internal` `403`)       | `PASS`                                  |
| `D` | Global uniqueness & zero cross-tenant disclosure (`409 CONFLICT`)                            | `MerchantCustomDomainLifecycleIntegrationTests`, `uk_tenant_domains_host`                             | `PASS`                                  |
| `E` | Domain-separated SHA-256 challenge storage & in-memory-only one-time token UI                | `verify-10c5.mjs` (zero `localStorage`/`sessionStorage` writes), `DnsChallengePanel`                  | `PASS`                                  |
| `F` | Out-of-transaction DNS TXT verification (synthetic fake resolver), multi-TXT & expiry        | `DnsTxtResolverUnitTests` (`2/2`), `MerchantDomainDnsVerificationIntegrationTests` (`3/3`)            | `PASS`                                  |
| `G` | Challenge rotation & stale TXT / concurrent rotation or disconnect takeover defense          | `MerchantDomainDnsVerificationIntegrationTests` (`409` on stale version/generation)                   | `PASS`                                  |
| `H` | Real public DNS resolution (`CNAME`/`A`/`AAAA` and `_commerceos-challenge.*` TXT)            | Deferred pending domain registration (`R-01`) & cloud ingress (`R-07`)                                | `BLOCKED_BY_EXTERNAL_DEPENDENCY`        |
| `I` | DNS proof alone never routes publicly (`routing_enabled=false`, `tls_status=PENDING`)        | `verify-10c6.mjs` (`dns_only_ineligible_and_caddy_local_tls_ok`), `TenantHostResolver`                | `PASS`                                  |
| `J` | Hardened Caddy `ask` oracle (auth, cookie rejection, rate guard, local-CA handshake)         | `verify-10c4.mjs` (`LIVE_10C4_ON_DEMAND_TLS_ELIGIBILITY_OK`), `verify-10c6.mjs` (`caddy:2.11.9-alpine`) | `PASS`                                  |
| `K` | Real public Let's Encrypt / ZeroSSL ACME certificate issuance & renewal                      | Local ephemeral CA only (`productionAcmeUsed: false`, `TLS-01` open)                                  | `BLOCKED_BY_EXTERNAL_DEPENDENCY`        |
| `L` | Version-/host-bound TLS activation & delayed callback rejection (`409`)                      | `InternalTlsLifecycleIntegrationTests`, `verify-10c6.mjs` (`delayedAct.status === 409`)               | `PASS`                                  |
| `M` | Dual-node storefront isolation, host-only cookies & `X-Tenant-Id` spoof rejection            | `verify-10c3.mjs`, `verify-10c6.mjs` (`dual_node_routing_isolation_and_spoof_defense`, `:3125`/`:3126`) | `PASS`                                  |
| `N` | UI disconnect works under `BLOCKED_BY_PENDING_PHASE_10E` + immediate PG/outbox revocation    | `verify-10c6.mjs` (`ui_disconnect_immediate_revocation_and_delayed_reject`, `outboxPublished: 2`)     | `PASS`                                  |
| `O` | Redis outage continuity via authoritative PostgreSQL (`resolve_verified_domain`)             | `verify-10c6.mjs` (`redis_outage_authoritative_pg_continuity`, `SPRING_DATA_REDIS_TIMEOUT=500ms`)     | `PASS`                                  |
| `P` | Merchant RBAC (`OWNER`-only, `MANAGER` denied), workspace cache reset, axe & responsive UX   | `verify-10c5.mjs` (`0` axe across 5 WCAG tags desktop/mobile, `0px` overflow across 8 viewports)      | `PASS`                                  |

> Manual `NVDA` screen-reader verification remains tracked under `A11Y-01` (`MANUAL_NVDA_PENDING`); manual primary-domain switching is not exposed via the backend REST API yet (honestly disclosed in `DomainsPage`).

### Integrated Local Acceptance (`verify-10c6.mjs`)

- Evidence: [`docs/evidence/phase-10c/verify-10c6-results.json`](../docs/evidence/phase-10c/verify-10c6-results.json) — marker **`LIVE_10C6_CUSTOM_DOMAIN_TLS_CLOSURE_OK`** (`completedAt: 2026-12-31T10:30:21.605Z`).
- All **7/7** integrated checks passed (`permanent_subdomain_ui_and_10e_gate`, `pending_domain_blocked_by_tls_oracle`, `dns_only_ineligible_and_caddy_local_tls_ok`, `dual_node_routing_isolation_and_spoof_defense`, `ui_disconnect_immediate_revocation_and_delayed_reject`, `worker_outbox_invalidation_published` with `outboxPublished: 2`, `redis_outage_authoritative_pg_continuity`).
- `caddyImage: "caddy:2.11.9-alpine"`, `productionAcmeUsed: false`, `hostTrustStoreModified: false`, persistent DB untouched during the live run (`064|64|0`).
- **Operational finding captured in runbook §8:** `StorefrontReadService.getConfig()` performs 3 sequential Redis reads before falling back to PostgreSQL; keeping `SPRING_DATA_REDIS_TIMEOUT` bounded (`500ms` in `verify-10c6.mjs`) relative to `STOREFRONT_API_TIMEOUT_MS` prevents Next.js SSR timeouts during Redis outages.

### Environmental Recovery, Regression & Workspace Gates

- **Docker Desktop recovery:** Initial `10C.6` backend run (`task-15055`) halted at suite `97` when Windows Docker Desktop's engine pipe returned HTTP `500` on `CreateContainerCmdExec` (`3.499 GiB` VM holding static Testcontainers singletons until JVM exit). Running `docker desktop restart` inside a runner sub-shell (`task-15109`) only stayed alive while the sub-shell existed (`CURRENT_STATE.md` §3 note 2). After manual Docker Desktop startup outside the runner (`2027-01-01`, Engine `29.9.3`), all Compose services (`postgres`, `redis`, `minio`) returned healthy with zero volume resets or unrelated container changes.
- **Backend regression & calendar-year fix:**
  - Full `mvnw -B -ntp clean verify` (`task-15156`, `1h 14m`, zero Docker crashes) executed all **`150`** Surefire suites / **`773`** tests: **`772` passed, `1` failure, `0` errors, `0` skipped**.
  - Single failure: `OrderSnapshotAndNumberingIntegrationTest.immutableOrderSnapshotsSurviveCatalogEditsArchivalAndAddressUpdates:242` hardcoded `"ORD-2026-00001"` instead of deriving `fiscalYear` in the tenant timezone (`Asia/Kolkata`) on `2027-01-01` (`"ORD-2027-00001"`). Fixed line `242` (from `draft.dbNow()` in `Asia/Kolkata`) and rollback assertion line `310` (current `Asia/Kolkata` year) — **zero `src/main` changes**.
  - Post-fix `mvnw -B -ntp verify "-Dtest=OrderSnapshotAndNumberingIntegrationTest"` (`task-15192`): **`3/3` passed**, packaged JAR **`105,331,510` bytes**, CycloneDX BOM **`191` components** (`bom.json`).
  - Post-format `mvnw -B -ntp spotless:check checkstyle:check` (`task-15201`): Spotless clean (**`965`** Java + **`8`** format files), Checkstyle **`0` violations**.
  - Full clean `mvnw clean verify` on the fixed SHA (`2027-01-01`) is additionally verified in `10C.6` GitHub Actions CI.
- **OpenAPI drift (`task-15150`):** `pnpm openapi:check` passed (`OpenApiContractSyncTest` `1/1`, zero OpenAPI or `@commerceos/api-client` drift).
- **Consolidated workspace gates (reused from `task-15098`, exit `0`, zero frontend source changes since):**
  - Vitest **`453/453`** across **`103`** files (`packages/api-client` `8/8`, `packages/ui` `5/5`, `packages/validation` `7/7`, `apps/merchant-dashboard` `192/192` across `44` files, `apps/platform-admin` `1/1`, `apps/storefront` `240/240` across `55` files).
  - `pnpm format:check` clean, `pnpm -r peers check` clean, `pnpm typecheck` **`6/6`**, `pnpm lint` **`0` errors / `0` warnings**, `pnpm build` **`6/6`**, `pnpm audit --audit-level=high` **`0` high/critical** (`3 low | 5 moderate`), `git diff --check` clean.

### Persistent Compose PostgreSQL Upgrade (`V064 → V066`)

- **Pre-upgrade snapshot (`V064`):** `064|64|0`, checksum MD5 **`248ef682fdc3369c06bfe973bf648f2a`**, **`81` `FORCE RLS` tables**, `tenants=2`, `tenant_domains=2` (`kitroom.commerceos.local`, `loomcraft.commerceos.local`), `reserved_subdomains=31`, `products=12`, `orders=0`, `themes=2`, `pages=14`, `page_sections=14`, `audit_logs=83`, `outbox_events=0`, `merchant_users=0`, `memberships=0`; `app_runtime` `rolsuper=f, rolbypassrls=f, rolcreatedb=f, rolcreaterole=f, rolcanlogin=t`, `DELETE`-only on 8 mutable join/child tables (`cart_items`, `collection_products`, `customer_addresses`, `product_addons`, `product_attribute_values`, `product_categories`, `promotion_rules`, `variant_attribute_values`), zero `TRUNCATE`.
- **Pre-upgrade backup:** `C:\Projects\commerceos-backups\commerceos-pre-10c6-v064-20270101T060615Z.dump` (**`758,162` bytes**, SHA-256 **`50f9f118d2660a9bc00ac5b74f9dab700bde9247ad8e8170a1fc0c47f81fa15f`**) + `.sha256` sidecar; all 8 prior backup files preserved untouched.
- **Disposable restore verification:** Fresh `postgres:16.15-alpine` container (`01-init-roles.sh`) restored with `pg_restore --single-transaction --exit-on-error` -> **`PG_RESTORE_EXIT=0`**, zero warnings, exact matching `064|64|0`, checksum MD5, `81` `FORCE RLS`, all counts, `app_runtime` flags, and `resolve_verified_domain` ownership/ACL (**`DISPOSABLE_RESTORE_10C6_OK`**).
- **`MigrationRunnerMain` Pass 1 (`migration_owner`):** `MIGRATION_OK version=066 applied=2 flyway_elapsed_ms=1686 elapsed_ms=2394` (applied `V065` checksum `-474805446` and `V066` checksum `-1799217204`).
- **`MigrationRunnerMain` Pass 2 (idempotent):** `MIGRATION_OK version=066 applied=0 flyway_elapsed_ms=1315 elapsed_ms=2058`.
- **Post-upgrade invariants (`PERSISTENT_V064_TO_V066_UPGRADE_OK`):** `066|66|0`, historical `V001`–`V064` checksum MD5 unchanged (**`248ef682fdc3369c06bfe973bf648f2a`**), **`81` `FORCE RLS` tables**, all tenant/domain/reservation/business counts unchanged, `6/6` `V065` CHECK constraints, `2/2` new indexes, `kitroom.commerceos.local` & `loomcraft.commerceos.local` backfilled to `routing_enabled=t`, `app_runtime` `DELETE`/`TRUNCATE` on `tenant_domains`/`reserved_subdomains`/`tenants` = **`0`** & `TRUNCATE` anywhere = **`0`**, `public.resolve_verified_domain(text)` owned by **`rls_lookup_owner`** (`SECURITY DEFINER`, `search_path=pg_catalog, public`, `PUBLIC` revoked, `app_runtime` `EXECUTE`, returns `routing_enabled boolean`).
- **Dual packaged JAR boot (`DUAL_JAR_BOOT_V066_OK`, demo seeders & external delivery disabled):**
  - API (`/actuator/health`): HTTP **`200`** `{"groups":["liveness","readiness"],"status":"UP"}`.
  - API (`GET /internal/domains/tls-eligible?domain=kitroom.commerceos.local`): HTTP **`200`** `{"eligible":true,"normalizedHost":"kitroom.commerceos.local","tlsStatus":"PENDING","reason":"ELIGIBLE"}`.
  - Worker (`:8082/healthz`): HTTP **`200`** `{"status":"UP","dbUp":true,"loopHealthy":true,"uptimeSeconds":2,"loops":{"analytics_aggregation":0,"exports":0,"outbox":0,"payment_reconciliation":0,"retention":0,"shipping_reconciliation":0}}`.
  - Post-boot persistent DB snapshot unchanged: `066|2|2|31|12|0|83`.

### Operations Runbook & Preserved External / Phase `10E` Limitations

- **Operations runbook:** [`docs/operations/domain-and-tls-runbook.md`](../docs/operations/domain-and-tls-runbook.md) (registration/entitlement gate, DNS TXT verification & rotation, routing targets, Caddy `on_demand_tls` & internal token boundary, cert lifecycle/storage, disconnect vs external CA revocation limitation, `ADR-012` permanent subdomain recovery, troubleshooting incl. Redis timeout tuning, `TLS-01` checklist).
- **Retained external / deferred gates (unwaived):** `ADR-017` Option B (actual Assisted Pilot production deployment deferred until after `10G`), `ENT-01` (`FailClosedEntitlementChecker` `BLOCKED_BY_PENDING_PHASE_10E`), `TLS-01` (real public DNS & ACME), `EMAIL-01`, `R-01`–`R-05`, `R-07`, `PITR-01`, `KMS-01`, `MON-01`, `CADDY-CVE` (`caddy:2.11.9-alpine` Go `stdlib v1.27.3` `HIGH` advisories pending upstream Go `>= 1.27.5`), `A11Y-01` (`MANUAL_NVDA_PENDING`), `GH-01` (`MAIN_PROTECTED=False`), `DEP-01` (`3 low | 5 moderate`), manual CA revocation on disconnect, no backend REST endpoint for manual primary-domain switching, and offline `ADR-012` ownership recovery pending Phase `10F` admin console.
