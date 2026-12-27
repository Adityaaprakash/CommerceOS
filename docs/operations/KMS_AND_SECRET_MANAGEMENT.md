# CommerceOS — KMS & Secret Management Policy (`10P.2`)

Last updated: `2026-12-27` | Related gates: **`KMS-01`**, **`R-07`** (`PENDING_USER_ACTION`).

> **Zero production keys exist in this repository.** Local development keys are NEVER acceptable production KMS evidence.

---

## 1. Existing Encryption Architecture

`com.commerceos.shared.security.EnvelopeAesGcmCodec` already implements:

- Format: `env:v1:<kekId>:<dekIv>:<wrappedDek>:<dataIv>:<ciphertext>`
- Per-record random 256-bit DEK (`AES/GCM/NoPadding`, 12-byte IV, 128-bit tag)
- AAD binding on **both** wrapped DEK and payload ciphertext (tenant ID, connection ID, credential version, mode)
- Pluggable `@FunctionalInterface KekResolver` (`resolveById(String keyId)`) enabling zero-data-format-change migration to AWS KMS / GCP Cloud KMS / Vault once `R-07` selects the Indian cloud vendor.

Currently, `PaymentEnvelopeCryptoService` and `ShippingEnvelopeCryptoService` resolve KEKs from environment variables (`COMMERCEOS_PAYMENTS_KEK_KEY`, `COMMERCEOS_SHIPPING_KEK_KEY`) plus `previous-master-keys` maps.

---

## 2. Secret Class Inventory & Lifecycle Matrix

| #   | Secret Class                      | Key / Variable                                                                                            | Storage (Prod Target)                                                                | Access Scope                                                                          | Rotation Strategy                                                                                                                                 | Recovery Impact if Lost                                                                                           |
| --- | --------------------------------- | --------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------- |
| 1   | **Credential Encryption KEKs**    | `COMMERCEOS_PAYMENTS_KEK_KEY` (`active-kek-id`), `COMMERCEOS_SHIPPING_KEK_KEY`, `COMMERCEOS_AUTH_MFA_KEY` | KMS-backed Secret Manager + offline encrypted escrow                                 | API & Worker only                                                                     | Add new `kek-vN`, move prior key to `previous-master-keys`, re-encrypt lazily or via scheduled job, retire old key only after 0 references remain | **Severe:** Stored merchant gateway creds & TOTP factors become unreadable; MUST escrow independently of DB dumps |
| 2   | **Merchant Provider Credentials** | Razorpay `keyId`/`keySecret`, Shiprocket email/password                                                   | PostgreSQL `payment_connections` / `shipping_connections` (envelope-encrypted)       | Decrypted in-memory on API/Worker call only; never logged/returned                    | Merchant owner rotates via `/payments` or `/shipping` (`If-Match` + step-up MFA)                                                                  | Recoverable by re-entering from merchant's Razorpay/Shiprocket dashboard                                          |
| 3   | **Webhook Signing Secrets**       | Razorpay `webhookSecret`, Shiprocket `x-api-key`                                                          | Envelope-encrypted in DB (`previous_webhook_secret_expires_at` = `24h` grace window) | Webhook verifier only                                                                 | Rotate in provider & merchant UI; `24h` grace window prevents in-flight drops                                                                     | Update in both provider & merchant UI                                                                             |
| 4   | **Internal Tenant Host HMAC**     | `COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET`                                                                 | Secret Manager                                                                       | API + Storefront server BFF only (never browser)                                      | Coordinated dual-service restart during maintenance window                                                                                        | Temporary `403` on storefront BFF until re-synced                                                                 |
| 5   | **Internal Control Token**        | `COMMERCEOS_TENANCY_INTERNAL_CONTROL_TOKEN`                                                               | Secret Manager                                                                       | API + Ingress (`ask`) only                                                            | Coordinated update                                                                                                                                | TLS `ask` returns `403` until synced                                                                              |
| 6   | **Domain HMAC Signing Keys**      | `CATALOG_CURSOR`, `ORDERS_GUEST`, `CHECKOUT_QUOTE`, `EXPORTS_CURSOR`, `NOTIFICATIONS`                     | Secret Manager (distinct 32-byte keys recommended)                                   | API (and Worker for notifications)                                                    | Cursors/quotes rotate cleanly (ephemeral). **`ORDERS_GUEST` & `NOTIFICATIONS` preserve for active link/dedupe TTL (`30d`)**                       | Guest tracking OTP/links require re-issue                                                                         |
| 7   | **CSRF Signing Key**              | `COMMERCEOS_AUTH_CSRF_KEY`                                                                                | Secret Manager                                                                       | API only                                                                              | Maintenance rotation (invalidates active CSRF tokens; users refresh)                                                                              | Zero durable data loss                                                                                            |
| 8   | **Infrastructure Credentials**    | `DB_PASSWORD`, `FLYWAY_PASSWORD`, `REDIS_PASSWORD`, `S3_ACCESS_KEY`/`SECRET_KEY`, Email API key           | Secret Manager / IAM Task Role                                                       | Strict least-privilege per runtime (`migration_owner` ONLY in one-shot `migrate` job) | Managed rotation (`90d` max for static keys; prefer IAM roles on AWS)                                                                             | Temporary outage until re-injected                                                                                |

---

## 3. Incident Response — Suspected Secret Exposure

1. Identify affected secret class and commit/log/host surface.
2. Rotate/revoke the credential immediately at its source (Cloud IAM, DB role, Razorpay/Shiprocket, Secret Manager).
3. Invalidate impacted sessions (`merchant_sessions` / `shopper_sessions`) if auth/CSRF/MFA keys were exposed.
4. Inspect `audit_logs` and `platform_audit_logs` for unauthorized usage.
5. Purge leaked secret from any external log/issue artifact (never rewrite published Git history without explicit owner approval).
6. Record post-incident remediation and update `.gitleaksignore` only for proven false positives.

---

## 4. Target Cloud KMS Upgrade Path (Post-`R-07` Selection)

- **AWS (`ap-south-1`, Option A/B):** Create customer-managed symmetric KMS keys (`alias/commerceos-payments-kek`, `alias/commerceos-shipping-kek`, `alias/commerceos-auth-mfa-kek`) with automatic annual key rotation enabled, strict IAM key policies granting `kms:Decrypt`/`kms:GenerateDataKey` strictly to API/Worker roles, and CloudTrail auditing.
- Implement a KMS-backed `KekResolver` (or wrap the Base64 env KEKs via AWS Secrets Manager injected at container boot for the Assisted Pilot before scaling).
