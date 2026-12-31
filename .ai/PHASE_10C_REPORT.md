# CommerceOS — Phase 10C Report (Custom Domains, DNS Proof & Routing)

Last updated: `2026-12-31` | Scope: **Phase `10C.1`–`10C.3` (In Progress)** — `10C.4` (Caddy on-demand TLS / `ask` edge), `10C.5` (merchant domain UI & `ADR-012` recovery UI), `10C.6` (final regression & persistent DB upgrade), and Phase `10D` remain **deferred / not started**.

Starting baseline: Phase `10B` closure commit **`b404cfa13d213afb6c096711621417fd14df13d4`** (remote CI **`52746300489`**, **`5/5` passed**; `754/754` backend across `143` suites; `448/448` Vitest across `102` files; persistent Compose PostgreSQL **`V064`**, `64/64` applied, `0` failed, **`81` `FORCE RLS` tables**).

> Persistent Compose PostgreSQL stays untouched at **`V064`** (`064|64|0`, `81` `FORCE RLS` tables) throughout `10C.1`–`10C.3`. `V065` is verified strictly on disposable Testcontainers PostgreSQL instances.

## Checkpoint Matrix

| Checkpoint | Scope                                                                              | Commit | Remote CI | Status / Marker                                 |
| ---------- | ---------------------------------------------------------------------------------- | ------ | --------- | ----------------------------------------------- |
| **10C.1**  | Custom domain persistence (`V065`), normalization policy & merchant lifecycle APIs | `1368794` + `e1a224d` + `762a9d3` + `98ab401` | `52912057165` (`5/5`) | `PHASE_10C1_DOMAIN_LIFECYCLE_FOUNDATION_VERIFIED` |
| **10C.2**  | DNS TXT ownership proof, bounded resolver, challenge rotation & takeover defense   | Pending | Pending | `PHASE_10C2_DNS_OWNERSHIP_VERIFICATION_OK` |
| **10C.3**  | Host routing eligibility, secure disconnect & multi-instance cache invalidation    | Not started | — | — |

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
