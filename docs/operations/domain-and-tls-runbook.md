# CommerceOS — Custom Domains, On-Demand TLS & Routing Operations Runbook

Last updated: `2026-12-31` | Scope: **Phase 10C (`10C.1`–`10C.6`)** | External production gates preserved: **`TLS-01`**, **`R-01`**, **`R-07`**, **`ENT-01` (`BLOCKED_BY_PENDING_PHASE_10E`)**, **`CADDY-CVE`**.

> **Important Distinction (Local vs Production):** Phase `10C` verified on-demand TLS eligibility and TLS handshakes strictly against an **ephemeral local CA** inside `caddy:2.11.9-alpine` (`local_certs` / `tls internal`) with synthetic `.example` / `.local` hostnames. **Real public DNS resolution, public Let's Encrypt / ZeroSSL ACME certificate issuance, and legal/KYC ownership recovery remain open external gates (`TLS-01`, `R-01`, `R-07`).**

---

## 1. Custom Domain Registration & Entitlement Gate

- Endpoint: `POST /api/v1/merchant/domains` (Merchant Dashboard: **`/domains`**, alias `/merchant/domains`).
- Required authorization: workspace **`OWNER`** (`STORE_SETTINGS_MANAGE`), fresh **TOTP MFA step-up**, valid CSRF token, matching `X-Tenant-Id`, and active **`custom_domain_enabled`** entitlement.
- Under default runtime configuration (`FailClosedEntitlementChecker`, pending Phase `10E`), registration, challenge rotation, and DNS verification return **`403 BLOCKED_BY_PENDING_PHASE_10E`**. **Do not bypass or weaken `FailClosedEntitlementChecker` in production.**
- Protected namespaces rejected by `CustomDomainPolicy`: bare `baseDomain`, all `*.baseDomain` subdomains, loopback/internal suffixes (`localhost`, `localdomain`, `internal`, `home.arpa`, `invalid`, `arpa`), `merchantPortalOrigin`, `commerceos.auth.trusted-origins.{merchant,platform}`, and `commerceos.tenancy.protected-custom-domains`.
- Uniqueness is enforced globally by PostgreSQL `uk_tenant_domains_host` (`409 CONFLICT` leaks zero tenant ownership details).

## 2. DNS TXT Ownership Verification & Challenge Rotation

- Challenge record format: **`_commerceos-challenge.<normalizedHost>`** (`TXT`).
- Storage: only a domain-separated SHA-256 digest (`commerceos:domain-txt-proof:v1:{tenantId}:{domainId}:{host}:{generation}:{token}`) is stored in `public.tenant_domains.challenge_hash`. Plaintext tokens are returned **once** on registration or rotation and are held strictly in dashboard memory (never `localStorage` or `sessionStorage`).
- **Verify (`POST /api/v1/merchant/domains/{domainId}/verify`):**
  1. Short pre-check transaction (`If-Match`, expiry, idempotency, `FOR SHARE` authorization).
  2. Pure-Java JNDI DNS TXT lookup (`JndiDnsTxtResolverAdapter`: `2000ms` initial timeout, `1` retry, `<= 32` records, `<= 512` chars, multi-chunk RFC 1035 string concatenation) strictly **outside** database transactions and locks.
  3. Authoritative `FOR UPDATE` commit verifying unchanged `version`, `challenge_generation`, and `challenge_hash` (rejecting concurrent rotation or disconnect with `409`).
- **Rotate (`POST /api/v1/merchant/domains/{domainId}/challenge/rotate`):** requires strong numeric `If-Match`, increments `challenge_generation` monotonically, replaces `challenge_hash`, extends `challenge_expires_at` (`domain-challenge-ttl`, default `72h`, max `7d`), and invalidates all prior tokens.
- **Rate limits:** Redis-backed `PublicRateLimiter` (`FAIL_CLOSED`, default `10` requests per `15m` per tenant+IP); returns **`429`** with `Retry-After`.
- **DNS proof alone NEVER enables public storefront routing** (`routing_enabled` stays `false` and `tls_status` stays `PENDING`).

## 3. Routing-Target Configuration (DNS-Only)

- Configure deployment routing targets via environment variables (no hardcoded production IPs exist in repository code):
  - `COMMERCEOS_TENANCY_ROUTING_TARGET_CNAME` — ingress hostname (e.g. `edge.<your-domain>` after `R-01`/`R-07`).
  - `COMMERCEOS_TENANCY_ROUTING_TARGET_IPS` — comma-separated IPv4/IPv6 ingress addresses for apex records.
  - `COMMERCEOS_TENANCY_REQUIRE_ROUTING_TARGET_BEFORE_TLS` — defaults to `false`; set `true` in production only after routing targets are finalized.
- Internal readiness check: `GET /internal/domains/routing-target?domain=<host>` (returns `NOT_CONFIGURED`, `READY`, `MISMATCH`, `TIMEOUT`, or `UNAVAILABLE`; pure-Java JNDI `CNAME`/`A`/`AAAA`, zero outbound HTTP).

## 4. Caddy On-Demand TLS & Internal-Control Authentication

- Template: [`infrastructure/deployment/Caddyfile`](../../infrastructure/deployment/Caddyfile).
  - `admin off` disables Caddy's runtime admin API.
  - `on_demand_tls { ask http://127.0.0.1:8082/internal/domains/tls-eligible }` queries the loopback-only shim inside the Caddy container.
  - The shim strips `Cookie`, `Authorization`, `X-Internal-Control-Token`, `X-Forwarded-Host`, `X-Forwarded-For`, and `X-Internal-Tenant-*` headers, attaches `X-Internal-Control-Token`, and proxies to `api:8080` with `dial_timeout 3s` / `response_header_timeout 5s`.
- Backend internal boundary (`TenancySecurityConfigurer` + `InternalTlsController`):
  - Hidden from public OpenAPI (`/v3/api-docs`).
  - Rejects missing/invalid/duplicate `X-Internal-Control-Token` (`401`/`403`).
  - Rejects any request carrying end-user cookies (`__Host-cos_*`, `*_csrf`) with `403`.
  - Optionally restricts source IP via `COMMERCEOS_TENANCY_TRUSTED_INTERNAL_CIDRS`.
  - Bounded non-allocating fixed-window ask guard (`COMMERCEOS_TENANCY_TLS_ASK_MAX_PER_MIN`, default `120`; returns `429 Retry-After: 60` without host-keyed memory growth).
  - Returns `200` strictly for `status='VERIFIED'`, tenant `ACTIVE|RESTRICTED`, `tls_status != REVOKED`, and non-protected hosts. Allows `storefront_published=false` and `tls_status=PENDING|PROVISIONING|FAILED|ACTIVE` so certs bootstrap cleanly without circularity while `TenantHostResolver` still enforces `storefront_published=true`, `routing_enabled=true`, and `tls_status=ACTIVE`.
  - Metrics `commerceos.tenancy.tls.eligibility` and `commerceos.tenancy.tls.status_update` expose **low-cardinality tags only** (`outcome`, `reason`, `status`) — zero raw hostnames or tenant IDs.

## 5. Certificate Readiness, Activation & Storage

- Trusted edge/reconciler transitions call `POST /internal/domains/tls-status`:
  - Body: `{ domainId, normalizedHost, expectedVersion, tlsStatus, reason }`.
  - Allowed target statuses: `PROVISIONING`, `ACTIVE`, `FAILED`, `REVOKED` (`PENDING` rejected `400`).
  - Locks `tenants` (`FOR SHARE`) **before** `tenant_domains` (`FOR UPDATE`), verifies exact `normalizedHost`, `status='VERIFIED'`, and `version == expectedVersion`.
  - Delayed callbacks arriving after disconnect, rotation, host reassociation, or tenant suspension fail closed with **`409 CONFLICT`**.
  - On `CUSTOM` domains, `routing_enabled=true` is set **strictly** when `tls_status=ACTIVE`; `FAILED` and `REVOKED` set `routing_enabled=false`.
- **Certificate storage:** Caddy persists ACME account/certificate state in the Docker volume `pilot_caddy_data:/data` (`compose.prod.yaml`). Back up `/data` securely (restricted root/ops access, encrypted at rest) to avoid ACME rate-limit exhaustion on container rebuilds.
- **Image CVE status (`CADDY-CVE`):** `caddy:2.11.9-alpine` removes all `CRITICAL` CVEs from `2.10.2-alpine` but retains tracked `HIGH` Go `stdlib v1.27.3` advisories pending an upstream rebuild with Go `>= 1.27.5`. Re-scan before production launch.

## 6. Disconnection & Immediate Routing Revocation

- Endpoint: `POST /api/v1/merchant/domains/{domainId}/disconnect` (`OWNER`, fresh MFA step-up, `If-Match`).
- Intentionally **NOT** gated by `FailClosedEntitlementChecker` so merchants can always disconnect custom domains during plan restrictions.
- Rejects `SUBDOMAIN` rows (`409`, preserving `ADR-012`).
- Atomically sets `status='DISCONNECTED'`, `tls_status='REVOKED'`, `primary_flag=false`, `routing_enabled=false`, clears `challenge_hash`/`challenge_expires_at`, restores `primary_flag=true` on the permanent platform `SUBDOMAIN` if needed, writes `CUSTOM_DOMAIN_DISCONNECTED` audit log, enqueues `DOMAIN_ROUTING_INVALIDATED`, and fires best-effort `afterCommit` Redis fenced invalidation.
- **CA Revocation Limitation:** Disconnecting a custom domain **immediately stops CommerceOS routing and blocks future Caddy `ask` approvals**, **but does NOT automatically submit a certificate revocation request to an external ACME CA** (e.g., Let's Encrypt). Previously issued public certificates remain valid at the CA until natural expiry unless manually revoked via CA operations. Orders, invoices, content, and audit history are preserved.

## 7. Permanent Subdomain Reservation & `ADR-012` Recovery

- Platform subdomains (`<slug>.<baseDomain>`) are permanently recorded in `public.reserved_subdomains` and `public.tenant_domains` (`domain_type='SUBDOMAIN'`, `permanent=true`, `removable=false`).
- Archiving, disconnecting custom domains, or suspending a tenant **never** releases a slug back to public self-signup.
- **Ownership recovery boundary:** Self-service transfer/release and in-dashboard identity-document uploads are **disabled**. Requests require offline legal-entity and domain-control verification reviewed by platform operations with dual audit logging. Full platform-admin recovery tooling is deferred to **Phase `10F`**.

## 8. Troubleshooting & Failure Recovery

| Symptom                                  | First Check                                                                  | Resolution                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| ---------------------------------------- | ---------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `DNS_TXT_NOT_FOUND` / `DNS_TXT_MISMATCH` | Query `TXT _commerceos-challenge.<host>` externally                          | Verify exact token for latest `challenge_generation`; wait for DNS TTL; do not include extra quotes/whitespace.                                                                                                                                                                                                                                                                                                                                                                                        |
| `DNS_LOOKUP_TIMEOUT` / `503`             | Check resolver egress UDP/TCP `53`                                           | Confirm backend network can reach configured DNS resolvers; retry once healthy.                                                                                                                                                                                                                                                                                                                                                                                                                        |
| `429` on `/verify` or `/rotate`          | Inspect `Retry-After` response header                                        | Wait for cooldown window; avoid automated tight retry loops.                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `409` on `/internal/domains/tls-status`  | Compare `domainId`, `normalizedHost`, `version`, `status`, `tenant.status`   | Never force-update stale callbacks; re-read current domain row first; confirm domain was not disconnected or suspended.                                                                                                                                                                                                                                                                                                                                                                                |
| Caddy refuses TLS handshake              | Check backend `:8080/internal/domains/tls-eligible` status & Caddy JSON logs | `400`=malformed host, `403`=protected/suspended/revoked, `404`=pending/disconnected/unknown, `429`=ask rate guard, `503`=DB outage.                                                                                                                                                                                                                                                                                                                                                                    |
| Redis outage during disconnect           | Check `commerceos-redis` & `outbox_events` (`DOMAIN_ROUTING_INVALIDATED`)    | Storefront routing remains authoritative via PostgreSQL `resolve_verified_domain` (zero stale positive cache). Outbox retries with backoff once Redis recovers; `DomainRoutingCacheService` Lua fencing ignores out-of-order deliveries. **Timeout tuning:** `StorefrontReadService` performs sequential cache reads before DB fallback; keep `COMMERCEOS_REDIS_TIMEOUT` low enough (`<= 1s` or raise `STOREFRONT_API_TIMEOUT_MS` above `3×` Redis timeout) so SSR does not time out during an outage. |

## 9. Production DNS & ACME Acceptance Checklist (`TLS-01`, Deferred to `Remaining 10P`)

Before marking `TLS-01` complete:

- [ ] Production domain registered (`R-01`) and approved Indian-region cloud ingress provisioned (`R-07`).
- [ ] `caddy` base image re-scanned (`CADDY-CVE` resolved on Go `>= 1.27.5` or risk formally accepted).
- [ ] Real public `CNAME` / `A` / `AAAA` and `_commerceos-challenge.*` TXT records verified through public DNS resolvers.
- [ ] Real staging ACME issuance tested first (avoiding production rate limits), then production ACME issuance + renewal + persistent volume backup/restore verified.
- [ ] `COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN` and `COMMERCEOS_TENANCY_TRUSTED_INTERNAL_CIDRS` enforced from secret manager / private VPC.
- [ ] External monitoring verifies certificate expiry alert (`CommerceOsTlsCertificateExpiringSoon`, `< 14d`) and non-zero `commerceos_tenancy_tls_eligibility_total` scrape.
- [ ] End-to-end custom-domain disconnect confirmed to return non-200 immediately across all active storefront replicas and deny re-issuance at Caddy `ask`.
