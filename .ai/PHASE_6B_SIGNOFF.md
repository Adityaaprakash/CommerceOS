# CommerceOS — Phase 6B Engineering Sign-Off

**Phase:** Phase 6B — Merchant Payment Adapter (`6B.1`–`6B.5`)
**Date:** 2026-12-07
**Baseline Input Commit:** `0b1fe1c` (Phase 6A Sign-Off; remote CI `47852870744` `5/5`)
**Implementation Commits:** `600737b` (`6B.1`), `e540623` (`6B.2`–`6B.3`), `a568e65` (`6B.4`) + documentation closure commit (pending push & remote CI)

---

## 1. Scope Implemented vs. Intentionally Deferred

### Delivered in Phase 6B
1. **Batch 6B.1 — Payment Domain, Merchant Connections & Credential Encryption (`V039__payment_connections_and_attempts.sql`):**
   - Created `payment_connections` (`pconn_*`, `provider IN ('RAZORPAY')`, `mode IN ('TEST','LIVE')`, `external_account_id`, masked `key_id_masked`, envelope-encrypted credentials & webhook secret, `encryption_key_id`, `credential_version`, `status IN ('ACTIVE','DISABLED')`, `validation_status`, optimistic `version`, partial unique `uk_payment_connections_active_mode`).
   - Created `payment_attempts` with composite tenant FKs `(tenant_id, order_id)` -> `orders` and `(tenant_id, connection_id)` -> `payment_connections`, `local_operation_key`, `request_hash`, `provider_order_id`, `provider_payment_id`, `provider_payment_status`, `signature_verified`, `state IN ('CREATED','INITIATING','PENDING','AUTHORIZED','CAPTURED','FAILED','EXPIRED')`, `outcome_uncertainty`, `expected_amount_paise > 0`, lease columns + `chk_payment_attempts_lease_consistency`, and partial uniques `uk_payment_attempts_provider_order` and `uk_payment_attempts_active_order`.
   - Enforced `ENABLE`/`FORCE ROW LEVEL SECURITY` on both tables (**`52`** `FORCE RLS` tenant-scoped tables total) and granted `SELECT, INSERT, UPDATE` only to non-`BYPASSRLS` `app_runtime` (zero `DELETE` / `TRUNCATE`); `V001`–`V038` remain unmodified.
   - Built `com.commerceos.payments.domain` aggregates/policies (`PaymentProvider`, `PaymentMode`, `PaymentConnectionStatus`, `PaymentConnectionValidationStatus`, `PaymentAttemptState`, `PaymentOutcomeUncertainty`, `PaymentConnection`, `PaymentCredentialsPayload`, `PaymentAttempt`, `PaymentReceiptPolicy` 40-char `rcp_<36-hex>`).
   - Built `PaymentEnvelopeCryptoService` (per-record random 256-bit DEK AES-256-GCM wrapped by versioned KEK with AAD binding `tenantId|connectionId|credentialVersion|mode|kind` + `Arrays.fill` DEK clearing), `PaymentStartupValidator` (fails closed in `prod` if `fakeAdapterEnabled=true`, custom base URL, missing KEK, or non-`FAIL_CLOSED` rate limit), `MerchantPaymentConnectionService` (`OWNER` + `INTEGRATIONS_MANAGE` + recent MFA step-up + `If-Match` concurrency check + blocks disable/account swap with unresolved attempts).
2. **Batches 6B.2 & 6B.3 — Leased Razorpay Initiation, Wire Adapter & Timeout Reconciliation:**
   - Implemented `OrderPaymentAccessPort` / `OrderPaymentAccessService` in `orders` enforcing account or multi-order guest cookie ownership (`404` anti-IDOR), `PREPAID` + `PENDING_PAYMENT`, live inventory hold (`InventoryReservationPort.ReservationResult.isActive()`), and live coupon hold without cross-module cycles (`ModuleArchitectureTests` `2/2`).
   - Implemented `RazorpayPaymentProviderAdapter` (JDK `HttpClient` with `Redirect.NEVER`, bounded timeouts, Basic Auth, strict mode prefix validation, zero blind retries on `POST /v1/orders`, deterministic 4xx rejection vs timeout ambiguity) and `FakePaymentProviderAdapter` (strictly non-`prod` test double).
   - Implemented `PaymentInitiationService` keeping all external HTTP I/O strictly outside database transactions (`pg_advisory_xact_lock` + `READ COMMITTED` Transaction A -> `createOrder` / `findOrdersByReceipt` outside TX -> CAS lease fence `lease_owner` + `lease_generation` Transaction B), `GET /v1/orders?receipt=...` timeout/lost-response reconciliation, `AMBIGUOUS_MULTIPLE_MATCHES` permanent block, `TEST`/`LIVE` strict isolation, and bounded retry hold-TTL protection.
3. **Batch 6B.4 — Payment Verification APIs, Callbacks, OpenAPI & Security Hardening:**
   - Implemented `PaymentVerificationService` verifying HMAC-SHA256 strictly against persisted `providerOrderId + "|" + providerPaymentId` in constant time (`MessageDigest.isEqual`), cross-checking `GET /v1/payments/{id}` (`providerOrderId`, `expectedAmountPaise`, `currency = INR`, connected account), distinguishing `AUTHORIZED` vs `CAPTURED` vs `FAILED` observations without prematurely setting `orders.status = CONFIRMED`, auditing tampered attempts, and handling `application/x-www-form-urlencoded` Razorpay callbacks with open-redirect-safe `303 See Other` redirects pinned exclusively to server-verified `TenantContext.canonicalOrigin()`.
   - Added `CheckoutPaymentController` (`POST /api/v1/checkout/orders/{orderId}/payment-attempts`), `PaymentVerificationController` (`POST /api/v1/payments/verify`, `POST /api/v1/payments/callback/{attemptId}`), `MerchantPaymentIntegrationController` (`GET/PUT /api/v1/merchant/integrations/payments`, `GET /{id}`, `POST /test`, `POST /{id}/disable`), `IdentityAuthFilter` (`SHOPPER` audience on `/api/v1/payments/verify`), and `PaymentsSecurityConfigurer` (`PaymentCallbackTenantResolutionFilter` rejecting `X-Tenant-Id` spoofing).
   - Regenerated `packages/api-client/openapi/openapi.json` and TypeScript client types (`@commerceos/api-client`) with zero drift.

### Intentionally Deferred to Subsequent Phases
- **Phase 6C:** Raw-body webhook ingestion (`webhook_events`), async capture verification, `orders.status = CONFIRMED`, inventory allocation (`reserved -> allocated`), coupon finalization (`RESERVED -> REDEEMED`), periodic reconciliation worker, `ADR-011` late-capture recovery / coupon overage handling, and automated refunds.
- **Phase 6D:** Cash on Delivery (`COD`) confirmation flow and `cod_collections` ledger.
- **Phase 7+:** Shipments, GST invoices/credit notes, returns/exchanges, email notifications, storefront/merchant UI screens (`Phase 8+`), and SaaS billing (`Phase 10D`).

---

## 2. Verification Evidence (`2026-12-07`, Batch 6B.5)

### Full Backend Regression & Packaging (`mvnw -B -ntp clean verify`)
- **Total:** **`505/505` tests passed across `82` Surefire suites** (`0` failures, `0` errors, `0` skipped).
- **Code Style & Architecture:** Spotless clean (`597` Java files + `7` format files), Checkstyle **`0` violations**, `ModuleArchitectureTests` (`2/2`), `OpenApiContractSyncTest` (`1/1`), CycloneDX BOM (`181` components in `apps/backend/target/bom.json`), boot JAR packaged (`apps/backend/target/commerceos-backend-0.1.0-SNAPSHOT.jar`), all migration files pure LF (`SQL_CRLF_COUNT=0`).
- **Key Phase 6B & Isolation Suites:**
  - `PaymentDomainAndCryptoUnitTests`: `2/2`
  - `PaymentSchemaAndConnectionIntegrationTest`: `2/2`
  - `RazorpayHttpAdapterWireContractUnitTests`: `1/1`
  - `PaymentInitiationAndReconciliationIntegrationTest`: `3/3`
  - `PaymentApiAndCallbackSecurityIntegrationTest`: `4/4`
  - `PostgresRlsAndContextIsolationIntegrationTest`: `53/53` (`52/52` tenant tables audited with `FORCE RLS`)
  - `PostgresRolesAndFlywayIntegrationTest`: `7/7`
  - `CatalogMigrationUpgradeIntegrationTest`: `1/1`
  - `OrderSchemaAndRlsIntegrationTest`: `2/2`

### Workspace & Supply-Chain Verification
- `pnpm openapi:check`: passed (`OpenApiContractSyncTest` `1/1`, zero drift)
- `pnpm format:check`: passed
- `pnpm -r peers check`: passed
- `pnpm typecheck`: passed across all `6` workspace packages
- `pnpm lint`: passed
- `pnpm test`: **`19/19`** Vitest tests passed (`packages/api-client` `7`, `packages/validation` `7`, `packages/ui` `1`, `apps/platform-admin` `1`, `apps/storefront` `1`, `apps/merchant-dashboard` `2`)
- `pnpm build`: passed across all `6` workspaces (`vite build` + `next build` + `tsc --noEmit`)
- `pnpm audit --audit-level=high`: exited `0` (`1` low transitive dependency advisory, zero critical/high/moderate)

### Persistent Compose PostgreSQL Upgrade (`V038 -> V039`)
- **Pre-Upgrade Backup (`V038`):** Logical SQL dump captured in artifact scratch (`commerceos-v038-backup.sql`, `648,206` bytes); pre-upgrade baseline verified `038` (`50` `FORCE RLS` tables, `tenants=2, products=2, orders=0`).
- **`RUN_1` (Upgrade Execution):** Packaged JAR (`--spring.profiles.active=local`) applied `V039 - payment connections and attempts` in `00:00.327s`, started in `28.015s`; `/actuator/health` returned `{"groups":["liveness","readiness"],"status":"UP"}`.
- **`RUN_2` (Idempotent Restart):** Confirmed `Current version of schema "public": 039`, `Schema "public" is up to date. No migration necessary.`; `/actuator/health` returned `UP`.
- **Post-Upgrade DB Checks:** `39/39` successful Flyway migrations (`0` failed; `V039` checksum `-846141942`; preserved checksums `V032=-622452309`, `V033=1760958017`, `V034=1192614715`, `V035=1717696770`, `V036=1309320696`, `V037=1292491589`, `V038=-266498082`); **`52` `FORCE RLS` tables**; `app_runtime` verified `rolsuper=false, rolbypassrls=false`; `payment_connections` & `payment_attempts` grants verified strictly `INSERT,SELECT,UPDATE` (zero `DELETE`); preserved rows (`tenants=2, products=2, orders=0, payment_connections=0, payment_attempts=0`).

### External Razorpay Verification Status & Remaining Gates
- **`REAL_RAZORPAY_TEST_VERIFICATION_PENDING`:** No real Razorpay `rzp_test_*` credentials were present in `.env` or environment variables; external wire behavior is verified hermetically against `com.sun.net.httpserver.HttpServer` (`RazorpayHttpAdapterWireContractUnitTests`) and deterministic in-memory `FakePaymentProviderAdapter` while `prod` startup validation explicitly rejects fake adapters and custom URLs.
- Host scanners (`gitleaks`, `trivy`, `actionlint`) execute in remote GitHub Actions CI; `clamav` remains intentionally stopped on host between runs (`3583 MB` Docker VM limit); `MAIN_PROTECTED=False` manual owner gate remains open.
