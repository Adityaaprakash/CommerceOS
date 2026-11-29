# CommerceOS — Security Architecture

Status: Phase 0 remediated v0.2 | Verification target: **OWASP ASVS 5.0 Level 2** (not a compliance certification). Threat model and India legal/DPDP obligations require pre-launch external review (`R-05`, `R-08`).

## 1. Trust Boundaries & Identity Separation
Untrusted browsers, custom domains, file uploads, payment/shipping webhooks, and external APIs cross explicit ingress boundaries. Deny-by-default and least privilege apply at every layer.

### Identity & Session Boundaries (`ADR-003`)
Three completely isolated identity tables, session tables, token namespaces, and cookie names prevent cross-store enumeration and credential/session crossover:
1. **Shoppers (`shopper_identities`, `shopper_sessions`):** Strictly tenant-scoped (`UNIQUE(tenant_id, normalized_email)`). Cookie `__Host-cos_shopper` (host-only, `Secure`, `HttpOnly`, `SameSite=Lax`, `Path=/` so Next.js SSR receives authenticated state). Idle `24h`, absolute `30d`.
2. **Merchants (`merchant_users`, `merchant_sessions`):** Global identity supporting multi-store switching via explicit `X-Tenant-Id` request header (isolating parallel browser tabs across stores). Cookie `__Host-cos_merchant` (`Path=/`, `Secure`, `HttpOnly`, `SameSite=Lax`). Idle `30m`, absolute `12h`.
3. **Platform Operators (`platform_users`, `platform_sessions`):** Completely separate credential & MFA store. Cookie `__Host-cos_platform` (`Path=/`, `Secure`, `HttpOnly`, `SameSite=Lax`). Idle `15m`–`30m`, absolute `8h`–`12h`.

## 2. Threat Model & Mitigations
| Threat | Primary Controls | Required Verification |
|---|---|---|
| Cross-tenant IDOR / cache / pool leak | `tenant_id` scoped queries + composite FKs + PostgreSQL `FORCE RLS` + `app_runtime` without `BYPASSRLS` + transaction-only `set_config` fail-closed + tenant/revision-keyed caches | Adversarial 2-tenant suite (API, native SQL, HikariCP pool reuse, exports, jobs, media) |
| Cross-brand shopper leak | Tenant-scoped `shopper_identities`; separate shopper/merchant/platform cookies & tables | Register same email across 2 stores + DPDP delete on Store A leaves Store B untouched |
| Host spoof / domain takeover | Trusted edge strips `X-Forwarded-*`; Next.js BFF signs `X-Internal-Tenant-Host`; DNS TXT proof + Caddy `ask` TLS check; permanent subdomain reservation (`ADR-012`) | Forged `Host`/`X-Forwarded-Host`, pending/disconnected domain routing, subdomain reuse test |
| `SECURITY DEFINER` abuse | Fixed `SET search_path = pg_catalog, public`, `REVOKE ALL FROM PUBLIC`, `GRANT EXECUTE TO app_runtime`, strictly typed inputs returning minimal routing/lookup fields | SQL privilege audit + negative schema injection tests |
| Credential stuffing & session theft | Argon2id (benchmarked cost), per-IP/account throttling, breached-password screening, >=256-bit hashed tokens, rotation on login/MFA/elevation, revocation on reset/role removal | Login enumeration, fixation, replay, concurrent multi-tab revocation |
| Privilege escalation & insider abuse | Fixed `SystemRole` + `extra_permissions`, last-owner protection, mandatory MFA (`MFA_ENROLL_REQUIRED` gate), `platform_users` zero bypass, `support_grants` `<=60m` + dual audit | RBAC matrix negative tests, expired/revoked grant tests |
| CSRF & gateway `POST` callback issues | CSRF synchronizer token (`X-CSRF-Token`) + `Origin` verification on mutations; payment `POST` callbacks hit stateless signed handler redirecting `303` to `GET /checkout/confirmation` | Cross-origin write rejection + 3DS/Razorpay `POST` callback E2E |
| XSS & theme injection | Strict CSP (nonce-based if scripts needed, no `unsafe-inline`), sanitized limited rich text, allowlisted theme JSON schema, signed `noindex, no-store` previews | Stored/reflected XSS payloads, invalid theme schema/URL injection |
| Malicious upload & SSRF | Presigned MinIO/S3 quarantine -> size/magic-byte check -> ClamAV malware scan -> decode/re-encode strip EXIF -> publish safe derivative; default deny SVG; no arbitrary URL fetching | Polyglot file, zip/decompression bomb, EICAR malware sample, SVG XSS, private-IP SSRF |
| Price, stock & refund manipulation | Server quote re-verified in checkout TX, sorted `ORDER BY id FOR UPDATE` locks, atomic `INITIATING` payment lease, `orders` row lock for cumulative refunds | Concurrent last-unit race, price tamper, duplicate/concurrent refund tests |
| Webhook spoof / replay | Provider-specific `WebhookAuthenticator`: raw-body `HMAC-SHA256` (Razorpay) vs constant-time `x-api-key` + API confirm (Shiprocket); durable inbox + unique dedupe key | Invalid signature/key, replay, out-of-order, wrong-connection event tests |
| PII & secret exposure | Envelope/KMS encryption for gateway/webhook secrets, log/Sentry redaction, CSV formula escaping (`=,+,-,@,\t,\r`), short-lived signed URLs for invoices/returns/exports | Log grep scan, CSV injection test, unauthorized private URL test |

## 3. Authentication, MFA, and Step-Up Rules
- **Passwords & Accessible Auth (WCAG 2.2 SC 3.3.8):** Argon2id with unique per-user salts; minimum `12` chars for merchant/platform accounts, `8+` (recommended `12+`) for shoppers, max `>=64`; support passphrases and password-manager paste (`autocomplete="current-password"`, `autocomplete="one-time-code"`—never block paste). Generic responses on login/reset.
- **Verification & Reset Tokens:** >=256-bit CSPRNG, stored SHA-256 hashed, single-use, purpose-bound (`reset` 15–30 min, `email verify` 24h, `guest OTP` 10 min). Password reset revokes all active sessions in that identity pool.
- **Mandatory MFA Enrollment & Step-Up:** `OWNER`, `FINANCE`, any `MANAGER` with `REFUND_INITIATE` or `FINANCE_EXPORT`, and all `platform_users` cannot enter workspace APIs until MFA (`TOTP` or `WebAuthn`) is enrolled (`auth_state = MFA_ENROLL_REQUIRED` permits only `/auth/mfa/enroll`, `/auth/mfa/verify`, `/auth/logout`). **Step-up MFA** (`mfa_verified_at` within last `10 min`, refreshed via `POST /auth/mfa/step-up`) is mandatory for: password/MFA changes, payment/webhook credential updates, domain changes, support grant creation/subdomain recovery, CSV finance exports, and refunds `>= ₹5,000` (configurable lower per tenant).

## 4. Database, Secrets, and Upload Controls
- **PostgreSQL Isolation (`ADR-002`):** Separate `migration_owner`, `app_runtime` (no `BYPASSRLS`), and `rls_lookup_owner`. Tenant queries enforce active Spring transaction + `set_config('app.tenant_id', ..., true)` failing closed otherwise.
- **Envelope Encryption:** Merchant Razorpay keys/secrets and Shiprocket credentials/webhook secrets are encrypted via Envelope Encryption (Data Encryption Key per tenant/record wrapped by external KMS/master key never stored in DB or Git). Separate `TEST` and `LIVE` credentials (`payment_connections.mode`); mock adapters cannot be enabled in `prod` Spring profile (`CODING_STANDARDS.md`).
- **Guest Order Tracking:** Never transmit long-lived guest access tokens in URL query strings. Email links use single-use tokens exchanged via `POST /track/exchange-token` into a short-lived `HttpOnly` guest-order cookie (`SameSite=Lax`, `Path=/`), or shoppers verify `orderNumber + email` via 6-digit OTP (`POST /track/verify`).

## 5. Privacy, DPDP Act & Release Gates
- **DPDP Act/Rules Readiness:** With India's DPBI established (Nov 2025), Consent Manager active (Nov 2026), and full fiduciary enforcement arriving **13 May 2027** (explicit notices, 72h breach reporting, verifiable access/deletion), `privacy_requests` supports both tenant-scoped registered shoppers and OTP-verified guest emails (`BR-DATA-01`), anonymizing personal data while restricting legally mandated financial invoices/orders under a documented retention schedule (`R-05`).
- **CI / Staging / Pre-Launch Gates:** CI runs secret scanning (gitleaks), dependency/SBOM checks, SAST, container scan, and adversarial two-tenant tests. Staging runs authenticated OWASP ZAP DAST and header/CSP audits. Zero unresolved Critical/High tenant-isolation, auth, or payment vulnerabilities may ship to Pilot or Commercial v1.
