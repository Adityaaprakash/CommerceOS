# CommerceOS — API Standards

Status: Phase 0 remediated v0.2 | REST + OpenAPI 3.1, JSON (`UTF-8`), base prefix `/api/v1`. Executable OpenAPI contracts are generated per module and validated against `packages/api-client` in CI.

## 1. Protocol, Workspace Context & Authorization
- **Transport & Proxy:** HTTPS only in production; same-origin `/api/*` reverse proxy per app (`ADR-004`). Content-Type `application/json`, errors `application/problem+json` (RFC 9457).
- **Namespaces:** `/auth`, `/storefront`, `/cart`, `/checkout`, `/payments`, `/track`, `/account`, `/merchant`, `/platform`, `/webhooks`, `/internal` (ingress/TLS internal only, blocked publicly at edge).
- **Tenant Resolution:**
  - `/storefront`, `/cart`, `/checkout`, `/track`, `/account`, and storefront `/auth`: resolved solely from ingress-verified `Host` (or HMAC-signed `X-Internal-Tenant-Host` from Next.js SSR).
  - `/merchant/*`: resolved solely from authenticated `merchant_users` session + required **`X-Tenant-Id`** UUID request header validated against active `memberships` on every request (`ADR-004`). Conflicting contexts or inactive memberships return `403`/`404`.
  - `/platform/*`: requires `platform_users` audience + mandatory MFA; tenant support mutations require an active `support_grants` reference.
- **DTO Strictness:** `camelCase`, RFC 3339 / ISO 8601 UTC timestamps, UUIDs, integer paise `{ "amountMinor": 129900, "currency": "INR" }` (`< 2^53 - 1`), `FAIL_ON_UNKNOWN_PROPERTIES` on mutations, no JPA entities exposed.

## 2. Errors, Status Codes, Lists & Concurrency
RFC 9457 Problem Details with stable `code`, `traceId`, and `violations`:
```json
{
  "type": "https://commerceos.example/problems/quote-changed",
  "title": "Checkout quote changed",
  "status": 409,
  "detail": "Item price or shipping charge changed since quote creation.",
  "instance": "/api/v1/checkout/orders",
  "code": "QUOTE_CHANGED",
  "traceId": "req-01J...",
  "violations": []
}
```
Canonical status codes:
- `200` / `201` (with `Location`) / `204`: synchronous success.
- `202`: accepted async command (export, delayed payment attempt init) with status polling URL.
- `400`: malformed syntax / unknown fields.
- `401`: missing/expired/invalid session or MFA challenge required.
- `403`: authenticated but lacking permission, CSRF invalid, or tenant restricted/suspended.
- `404`: missing or concealed cross-tenant resource.
- `409`: state conflict (`STOCK_UNAVAILABLE`, `QUOTE_EXPIRED`, `QUOTE_CHANGED`, `COUPON_INVALID`, `IDEMPOTENCY_CONFLICT`, `INVALID_TRANSITION`, `REFUND_LIMIT_EXCEEDED`, `PLAN_LIMIT_REACHED`, `DOMAIN_NOT_VERIFIED`).
- `412`: stale `If-Match` version on optimistic-locked edits.
- `422`: semantic validation errors (`VALIDATION_FAILED` with JSON-pointer `violations[]`).
- `429`: rate limit exceeded (`Retry-After`).
- `503`: external provider/dependency unavailable (`PROVIDER_UNAVAILABLE`).

**Pagination & Idempotency:** Keyset cursor `{ items, nextCursor, hasMore }` (default `20`, max `100`). `If-Match` version required on editable merchant resources. `Idempotency-Key` mandatory on checkout order placement, payment initiation, refunds, shipments, returns/exchanges, and tenant provisioning (retained 7 days; differing payload returns `409 IDEMPOTENCY_CONFLICT`).

**CSRF Contract:** Cookie-authenticated mutations require `Origin` match AND `X-CSRF-Token` header matching the session-bound token exposed via `GET /auth/session` / `GET /auth/csrf`.

## 3. Complete P0 Endpoint Inventory
Auth legend: `P` public/storefront, `C` shopper/verified guest, `M` merchant permission + `X-Tenant-Id`, `A` platform operator, `W` verified provider webhook, `I` private internal network only.

| Group | Method & Path (under `/api/v1`) | Auth & Key Contract |
|---|---|---|
| **Auth** | `GET /auth/session`, `GET /auth/csrf` | P/C/M/A; audience-aware session summary + CSRF token |
| | `POST /auth/register`, `POST /auth/login`, `POST /auth/logout` | P/C/M/A; audience-isolated (`shopper` tenant-scoped vs `merchant` vs `platform`) |
| | `POST /auth/verify-email`, `POST /auth/password/reset-request`, `POST /auth/password/reset` | P; generic non-enumerating responses, single-use hashed tokens |
| | `POST /auth/mfa/enroll`, `POST /auth/mfa/verify`, `POST /auth/mfa/step-up`, `POST /auth/mfa/recovery` | Challenge/authenticated; `step-up` refreshes `mfa_verified_at` |
| | `GET /auth/workspaces` | M; lists authorized `memberships` via `SECURITY DEFINER` lookup |
| **Storefront** | `GET /storefront/config`, `GET /storefront/pages/{slug}` | P; published theme revision & legal/policy pages |
| | `GET /storefront/products`, `GET /storefront/products/{slug}` | P; published products, variants, add-ons, size guides, country of origin |
| | `GET /storefront/collections`, `GET /storefront/collections/{slug}` | P |
| | `GET /storefront/search/suggestions` | P; prefix + trigram autocomplete, rate-limited |
| | `GET /storefront/serviceability` | P; PIN code delivery & COD eligibility check |
| **Cart & Checkout** | `GET/DELETE /cart`, `POST /cart/items`, `PATCH/DELETE /cart/items/{id}`, `PUT/DELETE /cart/coupon`, `POST /cart/merge` | C; anonymous `GET` lazy (`0` DB rows); `PATCH` requires exact `If-Match` & is strictly quantity-only (config edit replaces item); `POST /cart/merge` retries/completes guest cookie merge exclusively for authenticated shoppers |
| | `POST /checkout/quote` | C; address, PIN, shipping method, coupon, `cartVersion` -> 10m quote |
| | `POST /checkout/orders` | C; `Idempotency-Key`; TX quote-reverify + stock/coupon lock + order + hold |
| | `GET /checkout/orders/{id}/status`, `POST /checkout/orders/{id}/payment-attempts` | C; polls state (`200`), retries eligible payment within hold TTL |
| | `POST /payments/verify`, `POST /payments/callback/{attemptId}` | C/Callback; `verify` checks server gateway; `callback` redirects `303 GET` |
| **Guest Track** | `POST /track/request-otp`, `POST /track/verify`, `POST /track/exchange-token` | P -> C; sets short-lived `HttpOnly` guest-order cookie (no URL tokens) |
| | `GET /track/orders/{orderNumber}`, `GET /track/orders/{orderNumber}/invoice` | C (guest-order cookie) |
| **Account** | `GET/PATCH /account/profile`, `GET/POST /account/addresses`, `PATCH/DELETE /account/addresses/{id}` | C |
| | `GET /account/orders`, `GET /account/orders/{id}`, `GET /account/orders/{id}/invoice` | C |
| | `POST /account/orders/{id}/cancellation-requests` | C; auto-approves pre-pack, queues post-pack review |
| | `GET/POST /account/returns`, `GET /account/returns/{id}`, `POST /account/returns/{id}/cancel` | C |
| | `GET/POST /account/privacy-requests` | C (or verified guest OTP); DPDP export/deletion requests |
| **Merchant** | `GET/POST /merchant/products`, `GET/PATCH /merchant/products/{id}`, `POST /merchant/products/{id}/publish\|archive` | M (`If-Match`) |
| | `POST /merchant/products/{id}/variants`, `PATCH /merchant/products/{id}/variants/{variantId}` | M (`If-Match`) |
| | `GET/POST/PATCH /merchant/attributes`, `GET/POST/PATCH /merchant/addons`, `GET/POST/PATCH /merchant/size-guides` | M |
| | `GET/POST/PATCH /merchant/collections`, `GET/POST/PATCH /merchant/categories` | M |
| | `POST /merchant/media/uploads` | M; returns presigned MinIO/S3 quarantine upload URL |
| | `GET /merchant/inventory`, `GET .../movements`, `POST /merchant/inventory/adjustments` | M; `operationKey` required |
| | `GET /merchant/orders`, `GET /merchant/orders/{id}`, `GET /merchant/orders/{id}/invoice`, `GET .../credit-notes` | M |
| | `POST /merchant/orders/{id}/cancel`, `POST /merchant/cancellations/{id}/approve\|reject` | M |
| | `POST /merchant/orders/{id}/cod-collect`, `POST /merchant/orders/{id}/cod-reconcile` | M |
| | `POST /merchant/orders/{id}/shipments`, `POST /merchant/shipments/{id}/pack\|dispatch\|deliver\|exception\|rto` | M (`Idempotency-Key` on create) |
| | `POST /merchant/orders/{id}/refunds` | M (`REFUND_INITIATE` + step-up MFA above threshold + `Idempotency-Key`) |
| | `GET /merchant/returns`, `POST /merchant/returns/{id}/approve`, `POST /merchant/returns/{id}/reject`, `POST /merchant/returns/{id}/receive`, `POST /merchant/returns/{id}/inspect`, `POST /merchant/returns/{id}/resolve`, `POST /merchant/returns/{id}/exchange` | M (`Idempotency-Key` on exchange/resolve) |
| | `GET /merchant/payments`, `GET /merchant/refunds`, `GET /merchant/customers`, `GET /merchant/customers/{id}` | M |
| | `GET/POST/PATCH /merchant/coupons`, `GET/POST/PATCH /merchant/shipping-zones`, `GET/POST/PATCH /merchant/tax-rules` | M |
| | `GET /merchant/analytics`, `POST /merchant/exports`, `GET /merchant/exports/{id}` | M (`FINANCE_EXPORT`) |
| | `GET/PATCH /merchant/settings`, `GET/PUT /merchant/integrations/payments\|shipping`, `POST .../test` | M (`OWNER`; `TEST` vs `LIVE` mode) |
| | `GET/PATCH /merchant/storefront/theme`, `GET/POST/PATCH /merchant/storefront/pages`, `POST /merchant/storefront/preview\|publish` | M (`THEME_PUBLISH` on publish) |
| | `GET/POST /merchant/domains`, `POST /merchant/domains/{id}/verify`, `DELETE /merchant/domains/{id}` | M (`OWNER`) |
| | `GET/POST/PATCH/DELETE /merchant/staff`, `POST /merchant/staff/invitations`, `POST /merchant/staff/invitations/accept` | M (`OWNER`; last-owner protected) |
| | `GET /merchant/audit`, `GET /merchant/subscription`, `POST /merchant/subscription/change-plan`, `GET /merchant/onboarding` | M |
| **Platform** | `POST /platform/signup` (self-serve owner flow) & `POST /platform/tenants` (A assisted) | P/A (`Idempotency-Key`) |
| | `GET /platform/tenants`, `GET /platform/tenants/{id}`, `POST /platform/tenants/{id}/suspend\|reactivate\|exports` | A (`platform_audit_logs`) |
| | `GET/POST /platform/plans`, `GET /platform/subscriptions`, `GET /platform/domains`, `GET /platform/analytics`, `GET /platform/operations`, `GET /platform/audit` | A; zero customer PII |
| | `POST /platform/operations/outbox/{id}/replay`, `POST /platform/domains/recover-subdomain` | A (step-up MFA) |
| | `POST /platform/support-grants`, `POST /platform/support-grants/{id}/revoke` | A (step-up MFA) |
| **Webhooks & Internal** | `POST /webhooks/commerce-payments/{connectionRef}` | W; raw-body `HMAC-SHA256` + `webhook_events` |
| | `POST /webhooks/shipping/{connectionRef}` | W; constant-time `x-api-key` + `webhook_events` |
| | `POST /webhooks/subscription-billing` | W; platform billing HMAC + `platform_webhook_events` |
| | `GET /internal/domains/tls-eligible` | I; Caddy `on_demand_tls` `ask` check (blocked publicly) |

## 4. Contract Lifecycle
OpenAPI specs are generated per CI build; `packages/api-client` regenerates TypeScript clients deterministically and CI fails on uncommitted drift. Breaking changes in `/api/v1` require an ADR and version bump. Every endpoint test suite covers `401`/`403`/`404`, two-tenant isolation, validation errors, `If-Match`/`Idempotency-Key` conflicts, and keyset pagination.
