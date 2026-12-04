# CommerceOS — System Architecture

Status: Phase 0 remediated v0.2 + Phase 1A baseline reconciled | See [ARCHITECTURE_DECISIONS.md](./ARCHITECTURE_DECISIONS.md) for full ADRs (`Phase 1B+` modules/infra remain design baseline).

## 1. Architecture and stack
**Modular monolith** on **Java 21 LTS**, **Spring Boot `4.2.0`** (verified in Phase 1A with **Spring Modulith `2.2.0`**, Spring Security `7.2.0`, Spring Data JPA / Hibernate `7.4.15.Final`, **Jackson `3.1.8`**, **Flyway `12.11.0`**, **PostgreSQL JDBC `42.7.14`**, **springdoc-openapi `3.2.1`**, and **Testcontainers `2.0.5`**; retaining documented ADR-014 fallback to Spring Boot 3.5.x LTS only if future external SDK integration exposes a blocking conflict), Maven Wrapper (`mvnw`). Explicit static Java mapping functions over MapStruct (`ADR-008`).

Backing services: **PostgreSQL** (primary & RLS), **Redis** (disposable cache, rate limits, surrogate invalidation), **MinIO** (local/CI S3-compatible storage) + **ClamAV** (local/CI upload malware scanner), **S3-compatible object storage** in an Indian region in production (`ADR-013`), Docker Compose.

Frontend applications: **3 apps**—`apps/storefront` (**Next.js `16.4.6`**, React `19.3.1`, TypeScript `6.0.3`), `apps/merchant-dashboard` (**React `19.3.1` / Vite `8.4.0`**, TypeScript), and `apps/platform-admin` (**React `19.3.1` / Vite `8.4.0`**, TypeScript)—sharing **3 consolidated packages** (`packages/ui`, `packages/api-client`, `packages/validation`). Tailwind CSS `4.3.5` (`@theme`), Radix/utility UI primitives (`shadcn/ui` style), Lucide, TanStack Query, Zustand (UI-local only), React Hook Form + Zod, Recharts `3.11.2` (`react-is 19.1.10`, React 19 peer compatibility verified in Phase 1A), ESLint `10.16.0`, Prettier `3.8.1`, Vitest `5.1.2` / Playwright `1.65.1` / MSW.

External providers: **Razorpay** (merchant-owned credentials / evaluated Partner OAuth for commerce; separate platform account for SaaS billing), **Shiprocket** + manual courier fallback, and abstract `EmailProviderPort` sending from a verified platform transactional domain (`Reply-To` merchant support). All provider permissions and billing flows remain **Provisional** (`R-03`, `R-04`).

```mermaid
flowchart TD
  C[Shopper] --> E[Cloudflare / Caddy Ingress + TLS + WAF]
  M[Merchant] --> E
  A[Platform operator] --> E
  E -->|Verified host| S[Next.js Storefront]
  E -->|Admin/Platform origins| D[Merchant & Platform Vite SPAs]
  S -->|Same-origin /api + signed internal host| B[Spring Boot API Profile]
  D -->|Same-origin /api + X-Tenant-Id| B
  B --> P[(PostgreSQL + RLS)]
  B --> R[(Redis)]
  B --> O[S3 / MinIO + ClamAV]
  W[Spring Boot Worker Profile] -->|FOR UPDATE SKIP LOCKED| P
  W --> R
  W --> O
  W --> G[Razorpay / Shiprocket / Email Adapters]
  G -->|HMAC / x-api-key| H[Verified Webhook Ingress]
  H --> B
```

### Ingress, Host Resolution, and Cache Safety
- **One origin per app** with `/api/*` reverse-proxied to Spring Boot (`ADR-004`). Custom merchant domains (`kitroom.in`) proxy `/*` to `apps/storefront` and `/api/*` to Spring Boot API; `merchant-dashboard` (`app.commerceos.in`) and `platform-admin` (`admin.commerceos.in`) use separate origins, auth audiences, and cookie names.
- **Trusted internal SSR calls:** Edge/ingress (Cloudflare / Caddy) strips client-supplied `X-Forwarded-Host` / `X-Internal-*` headers and forwards only verified hostnames (`tenant_domains` allowlist; Caddy `on_demand_tls` queries internal `GET /internal/domains/tls-eligible?domain=...`). Next.js BFF/SSR calls Spring Boot internally with `X-Internal-Tenant-Host` + HMAC signature (`X-Internal-Signature` + timestamp) so internal calls cannot be spoofed. Unknown, pending, or unpublished hosts fail closed (`404`/`503` neutral unavailable).
- **Cookie & callback paths:** Shopper session cookies use `Path=/` (`HttpOnly`, `Secure`, `SameSite=Lax`, host-only) so Next.js SSR routes receive authenticated session state. External payment gateway `POST` callbacks land on a stateless endpoint that validates non-cookie signed reference and redirects `303 See Other` to `GET /checkout/confirmation`.
- **Cache safety:** Zero shared caching for `/account`, `/cart`, `/checkout`, `/merchant`, `/platform`, or preview routes (`Cache-Control: private, no-store`). Next.js storefront avoids stale multi-instance local route/data caches (`cache: 'no-store'` or shared Redis cache handler), relying on backend Redis / CDN surrogate caches keyed by `(tenantId, canonicalHost, locale, catalogRevision, themeRevision, normalizedQuery)` purged atomically on publish/domain change.

## 2. Monorepo structure
```text
commerce-os/
  apps/
    backend/                   # Maven Wrapper, src/main/java/com/commerceos/{module}
    storefront/                # Next.js SSR storefront
    merchant-dashboard/        # React + Vite merchant workspace
    platform-admin/            # React + Vite platform administration
  packages/
    ui/                        # Shared design tokens CSS + shadcn/ui accessible primitives
    api-client/                # OpenAPI-generated client + TypeScript DTO types
    validation/                # Shared Zod schemas & formatting helpers
  infrastructure/{docker,deployment,monitoring}/
  docs/{adr,architecture,api,security,runbooks}/
  .ai/                         # Authoritative Phase 0+ planning pack
  .github/workflows/
  compose.yaml
  .env.example
  .gitignore
  .gitattributes
  README.md
```
Use `pnpm` workspace + lockfile (`Node 22 LTS` verified). Backend modules follow `api`, `application`, `domain`, `infrastructure` subpackages where justified (never mandatory empty folders). Cross-module imports of repositories or JPA entities are prohibited and verified by Spring Modulith + ArchUnit.

## 3. Consolidated 11-Module Backend Architecture (Strict DAG)
The backend is structured as a strict **Directed Acyclic Graph (DAG)** of **11 cohesive domain modules** plus a minimal `shared` kernel (`Money`, `TenantId`, `ActorContext`, `Clock`, RFC 9457 exceptions, `IdempotencyService`, SPI interfaces `AuditRecorder`, `EntitlementChecker`, `NotificationPublisher`, `StoragePort`, and cross-module event records):

| # | Module | Owns (Entities & Responsibilities) | Allowed Dependencies (Acyclic DAG) |
|---|---|---|---|
| 0 | `shared` | Money (`BIGINT` paise), IDs, Clock, ProblemDetails, SPI ports (`AuditRecorder`, `EntitlementChecker`, `NotificationPublisher`, `StoragePort`), event records | *(none)* |
| 1 | `identity` | `shopper_identities` (tenant-scoped), `merchant_users` (G), `platform_users` (G), audience sessions, verification tokens, MFA factors, step-up, CSRF | `shared` |
| 2 | `tenancy` | Tenants, `reserved_subdomains`, `tenant_domains`, `tenant_settings` (legal/GST/fiscal), fixed `SystemRole` + `extra_permissions` `memberships`, `staff_invitations`, `onboarding_states`, workspace guard | `identity`, `shared` |
| 3 | `catalog` | Products (`hsn_code`, `country_of_origin`, `search_vector`), attributes, variants/SKUs, categories, collections, add-ons, `size_guides`, `product_images` + media quarantine/derivative pipeline | `tenancy`, `shared` |
| 4 | `inventory` | `stock_locations` (origin PIN/state), `inventory_items` (`low_stock_alert_active`), append-only `stock_movements` & `inventory_adjustments` (`adj:` movement key isolation), `stock_reservation_groups`, `stock_reservations`, global lock order (`tenants FOR SHARE/UPDATE -> stock_reservation_groups -> inventory_items (id ASC) -> stock_reservations -> stock_locations`), `InventoryReservationPort`, `InventoryAdjustmentService`, `InventoryThresholdService`, `LowStockAlertCoordinator` (`beforeCommit` net transition), `LowStockOutboxEventHandler`, hold expiry worker | `catalog`, `tenancy`, `shared` |
| 5 | `customers` | Tenant `customers`, `customer_addresses` (India recipient/phone/PIN/state), `privacy_requests`, dual shopper registration + lazy pre-4D initialization, `CustomerReadFacade` (guest-order linking + checkout summary), `CustomerPrivacyParticipant` SPI, `CustomerPrivacyOutboxEventHandler` | `identity :: application`, `tenancy :: application`, `shared :: *` |
| 6 | `orders` | `orders` (`parent_order_id`, `is_test`), `order_items`, `order_item_addons`, `order_status_history`, `sequence_counters`, `invoices`/credit notes, `cancellation_requests`, `return_requests`, `return_items`, `exchanges` | `catalog`, `inventory`, `customers`, `tenancy`, `shared` |
| 7 | `payments` | `payment_connections` (`TEST`/`LIVE`), `payment_attempts` (initiation lease), `transactions`, `cod_collections`, `refunds`, `refund_items`, `webhook_events`, reconciliation worker | `tenancy`, `orders` (query/settlement port), `shared` |
| 8 | `fulfilment` | `shipping_connections` (`webhook_secret_reference`), `shipping_zones` (rate/COD rules), serviceability, `shipments`, `shipment_items`, `tracking_events`, Shiprocket/manual adapters | `tenancy`, `catalog`, `inventory`, `orders` (query/fulfilment port), `shared` |
| 9 | `checkout` | `PricingCalculator` (`AuthoritativePricingService`), pure `PurePricingEngine` (`PlaceOfSupplyPolicy`, `TaxRuleMatcher`, `PricingMoneyArithmetic`, `LargestRemainderAllocator`), `tax_rules` (`TaxRuleService`, `MerchantTaxRuleController`, `TaxRuleJdbcRepository`); future `5B–6A`: `carts`, `cart_items`, `coupons`, `promotion_rules`, `coupon_counters`, `coupon_redemptions`, `checkout_quotes`, checkout TX orchestrator | `catalog`, `inventory`, `customers`, `tenancy`, `orders`, `payments`, `fulfilment`, `shared` |
| 10 | `storefront` | Constrained `themes` revisions, `pages`, `page_sections`, public catalog/config read projections, Redis cache invalidation | `catalog`, `tenancy`, `shared` |
| 11 | `platformops` | Plans, entitlements (`EntitlementChecker` impl), SaaS subscriptions, `billing_invoices`, `platform_webhook_events`, `support_grants`, **Auditing** (`audit_logs` + `platform_audit_logs`), **Outbox & Notifications** (`outbox_events`, `platform_outbox_events`, `processed_events`, `notification_logs`, `EmailProviderPort`), **Storage** (`StoragePort` S3/MinIO + ClamAV impl), **Analytics** (`commerce_events`, `daily_metrics`), **Exports** (`export_jobs`), retention purge workers | `identity`, `tenancy`, `catalog`..`storefront` (read facades/events only), `shared` |

### Explicit Cross-Cutting Capability Ownership & Cycle Prevention
- **Billing & Entitlements:** Owned by `platformops`; modules verify limits via `EntitlementChecker` SPI in `shared` (zero dependency from `tenancy`/`catalog` on `platformops`).
- **Media & Storage:** `catalog` owns product image metadata, validation, and derivative publishing; `platformops` provides `StoragePort` (S3/MinIO + ClamAV scanner) implemented against `shared` SPI so `catalog`, `orders` (invoices), `orders` returns (evidence), and `platformops` (CSV exports) share one secure storage pipeline with zero cycles.
- **Auditing, Outbox, Notifications, Analytics, Exports:** Owned by `platformops`; domain modules invoke `AuditRecorder` / `NotificationPublisher` in `shared` or emit `shared` domain events.
- **Payment/Fulfilment -> Orders updates:** `payments` and `fulfilment` invoke `orders` unidirectional ports (`OrderSettlementPort`, `OrderFulfilmentPort`) inside transactions for capture/dispatch/delivery/RTO, while `orders` triggers refunds via `RefundRequestedEvent` (`shared`) listened to by `payments` (`ADR-006`).
- **Outbox mechanism:** Use the single explicit `outbox_events` / `platform_outbox_events` tables (`FOR UPDATE SKIP LOCKED`), **not** Spring Modulith's duplicate `event_publication` JDBC table.

## 4. Critical Workflows
### Checkout & Payment
1. Validate tenant, cart ownership, PIN serviceability, and `checkout_quotes` (10-min TTL).
2. `POST /checkout/orders` (`Idempotency-Key`): inside **one DB transaction**, recompute fresh pricing/tax/coupon eligibility (reject `409 QUOTE_CHANGED` if increased/changed), aggregate variant + tracked add-on `component_variant_id` quantities per `inventory_id`, lock `inventory_items` in ascending `inventory_id` order (`FOR UPDATE`), lock `coupon_counters`, insert `orders`, `order_items`, `order_item_addons`, `stock_reservations` (15-min DB-clock hold), `coupon_redemptions`, `payment_attempts` (`CREATED`) or `cod_collections` (`DUE`), `idempotency_records`, and `outbox_events`, then **commit**.
3. Outside DB transaction, acquire `payment_attempts` lease (`CREATED -> INITIATING` via conditional update), check `GET /v1/orders?receipt=<local_operation_key>` on timeout ambiguity before creating a second Razorpay order, persist `provider_order_id`, and transition to `PENDING`.
4. Razorpay `POST` callback redirects `303` to `GET /checkout/confirmation`; webhook verification (`HMAC-SHA256` raw body) + `webhook_events` dedupe applies `CAPTURED` + `reserved -> allocated` atomically (`BR-INV-05` governs late capture recovery + audited coupon overage `ADR-011`).

### Shipping, Dispatch Invoicing & Returns
Merchant checks permissions and eligible quantities; creates `DRAFT` shipment (`shipment_items` constrained to same order); transitions `PACKED` -> `SHIPPED` on courier/manual handover, atomically deducting `on_hand` and `allocated` (for SKU + tracked add-ons) and allocating sequential GST/commercial `INVOICE` via `sequence_counters` (`ADR-009`). Returns inspect units (`RESTOCKABLE` vs `QUARANTINE`), create linked `replacement_orders` for equal-price exchanges (`BR-RET-03`), or lock `orders` + `payment_attempts`/`cod_collections` to issue `refunds` + `refund_items` + `CREDIT_NOTE`.

- **Deferred Order-Item Attribution Contract (`6A`/`7A`):** `stock_reservation_groups` (`order_id` nullable until `6A`) and `stock_reservations` (`UNIQUE (tenant_id, reservation_id, inventory_id)`, nullable `order_id`/`order_item_id`/`order_item_addon_id` composite FKs attached in `6A`) serve as the authoritative **aggregated inventory lock ledger** per reservation group and inventory row. Authoritative per-line-item and per-component attribution across shared SKUs, split shipments, and partial item cancellations resides cleanly on `order_items` and `order_item_addons` created in the same Phase `6A` transaction, allowing `7A` partial fulfilment and cancellation to release/deduct exact SKU + component quantities without duplicating `stock_reservations` lock rows.

### Inventory Adjustments & Low-Stock Alerts (Phase 4C Contracts)
- **Outer-Transaction Low-Stock Episode Evaluation (`TransactionSynchronization.beforeCommit`):** `LowStockAlertCoordinator` tracks `(tenantId, inventoryId) -> initialAlertActive` within the active DB transaction and evaluates `LowStockAlertPolicy.evaluateTransition` strictly at commit against the final `inventory_items` balance, committing `low_stock_alert_active` + `outbox_events` (`inventory.low_stock.v1`) atomically inside the active transaction without intermediate dip/recovery false positives and with full rollback protection.
- **Deferred Notification Delivery & `PUBLISHED` Semantics (Phase `4C` -> `7D` Cutover):** In Phase 4C, no SMTP/email transport or `NotificationPublisher` consumer exists yet. `LowStockOutboxEventHandler` intentionally logs `notificationDelivery=DEFERRED_TO_PHASE_7D, emailDelivered=false`, increments `commerceos.inventory.low_stock.outbox_deferred_ack`, and acknowledges the outbox row to `PUBLISHED` solely to avoid infinite worker retries or DLQ buildup; durable alert state remains on `inventory_items.low_stock_alert_active` and queryable via `GET /api/v1/merchant/inventory?lowStock=true`. When Phase `7D` implements merchant notification delivery, `LowStockOutboxEventHandler` cuts over to invoking `NotificationPublisher` / `notification_logs` creation and merchant recipient fan-out (and any backfill/digest for previously acknowledged active episodes reads `inventory_items WHERE low_stock_alert_active = true AND (on_hand - reserved - allocated) <= threshold`).
- **Generic Quarantine Release vs. Future Return Inspection (`4C` -> `7C`):** Phase 4C permits `OWNER`/`MANAGER` (`INVENTORY_MANAGE`) to move units `QUARANTINE -> ON_HAND` (`COUNT_CORRECTION`) while denying `FULFILMENT` (`403`). When Phase `7C` introduces customer return inspection (`return_requests`, `return_items`) and customized-item quarantine (`BR-INV-04`), `7C` must preserve return/custom quarantine provenance (`return_items` / non-restockable quarantine accounting) so generic manual `QUARANTINE -> ON_HAND` release cannot bypass return inspection or restock restricted customized units.

### Customers, Addresses & DPDP Privacy Contracts (Phase 4D)
- **Global Customer/Identity Lock Order:** `tenants (FOR SHARE) -> customers (FOR UPDATE) -> customer_addresses -> privacy_requests (FOR UPDATE) -> shopper_identities (FOR UPDATE) -> shopper_sessions / shopper_verification_tokens`. Both identity token validation (`verifyEmail`/`resetPassword`/`resendVerification`/`requestPasswordReset`) and erasure cascades acquire parent identity locks before touching `shopper_verification_tokens`, preventing AB-BA deadlocks (`40P01`) and post-anonymization reactivation.
- **Shopper Initialization & Pre-4D Backfill Safety:** `CustomerInitializationService` listens synchronously to `ShopperRegisteredEvent` (inside the registration TX) and also performs idempotent lazy initialization (`INSERT ... ON CONFLICT (tenant_id, shopper_identity_id) WHERE shopper_identity_id IS NOT NULL DO NOTHING` + re-select) for verified pre-4D shoppers upon first account interaction.
- **Synchronous Export Foundation & Deferred Modules:** `GET /api/v1/account/privacy-requests/{requestId}/export` serves `PersonalDataExportResponse` covering `identity` (email verification & login timestamps only, zero secrets), `customers`, `customer_addresses`, and `privacy_requests`, while explicitly declaring `deferredFutureModules` (`carts`, `checkout_quotes`, `orders`, `payments`, `fulfilment`, `returns`, `notifications`) and retaining schema columns `export_object_key`/`export_expires_at` for async Phase `7D`/`7E` S3 artifacts.
- **DPDP Erasure Cascade & Downstream Cutover:** Completing `DELETE` atomically removes `customer_addresses`, anonymizes `customers` (`status = 'ANONYMIZED'`, `normalized_email = NULL`, `phone = NULL`, `"Deleted Customer"`), scrubs `requester_email`/`requested_details` and overwrites `request_hash` across all `privacy_requests` for the customer (preserving zero-email keyed HMAC-SHA256 `requester_ref_hash`), scrubs/disables `shopper_identities` (`anonymized-<id>@anonymized.invalid`, `!erased!<id>`), revokes all active `shopper_sessions` (`DPDP_ANONYMIZED`) and tokens, invokes `CustomerPrivacyParticipant` SPI beans, and enqueues PII-free `customers.privacy.completed.v1` outbox events (`CustomerPrivacyOutboxEventHandler` acknowledges in Phase 4D prior to `7D` notification delivery). `PrivacyRequestService.processContinuityPrivacyRequest` requires an active MFA-enabled `PLATFORM` operator with fresh step-up verification for `SUSPENDED`-tenant legal continuity without opening suspended storefront/merchant HTTP routes. Future Phase `6A` attaches verified guest orders solely via `CustomerReadFacade.evaluateGuestOrderLinking` / `GuestOrderLinkingPolicy` (requiring explicit `historicalOrderExcluded` checks so re-registered accounts cannot claim anonymized historical orders).

### Pricing & India GST Tax Engine Contracts (Phase 5A)
- **Authoritative Calculation Pipeline (`PricingCalculator` -> `AuthoritativePricingService` -> `PurePricingEngine`):** Executes strictly inside `TenantTransactionExecutor.executeInTenantRepeatableReadTransaction` (`PROPAGATION_REQUIRED`, PostgreSQL `ISOLATION_REPEATABLE_READ`, `readOnly = true` standalone; joins active compatible outer TX cleanly when nested for Phase `6A`) without side effects or inventory holds. Resolves tenant status/GST settings (`TenantDirectory.findTaxSettings`), single active stock-location origin state (`InventoryReadFacade.findActiveStockLocation`), owned customer delivery address (`CustomerReadFacade.findOwnedAddressSnapshot`), batched published/active catalog pricing & normalized add-ons (`CatalogReadFacade.resolveConfigurationsForPricing`, zero client-supplied prices or tax overrides), and active tenant tax rules (`TaxRuleJdbcRepository`) from one coherent MVCC snapshot.
- **GST Modes, Place of Supply & Exact Reconciliation:** `UNREGISTERED` computes zero customer-facing GST while preserving displayed selling price; `COMPOSITION` emits `COMPOSITION_BILL_OF_SUPPLY` with zero GST on intra-state supplies and fails closed (`422 UNSUPPORTED_TAX_SCENARIO`) on inter-state outward supplies (`CGST Act Sec 10(2)(c)`, subject to `R-05`); `REGULAR` enforces GSTIN + origin-state consistency, selects `INTRA_STATE` (`CGST` + `SGST` for states/legislature UTs `DL`/`PY`/`JK`, or `CGST` + `UTGST` for `CH`/`DH`/`LD`/`AN`/`LA`) vs `INTER_STATE` (`IGST`), fails closed on `97 OTHER_TERRITORY`, and selects active rules using `(taxClass, HSN 8 > 6 > 4 > NULL, [min, max] unit price, [effectiveFrom, effectiveTo))`. Discounts allocate via exact `BigInteger` largest-remainder (`lineId ASC` tie-break), GST rounds via `BigDecimal` `HALF_UP`, already-expired `ACTIVE` tax rules prohibit reopening `effectiveTo` (`409 INVALID_TRANSITION`), and `MERCHANT_PREVIEW`/`STOREFRONT_PREVIEW` remain strictly `authoritative = false`. See [PHASE_5A_SIGNOFF.md](./PHASE_5A_SIGNOFF.md).

### Tenant Onboarding & Custom Domains
Verified `merchant_users` identity -> atomic idempotent provisioning (`platform_idempotency_records`, tenant, `OWNER` membership, defaults, trial grant) -> checklist (`TEST` gateway test checkout -> switch `LIVE` -> publish) -> DNS TXT verification -> Caddy `ask` TLS check (`ADR-012`).

## 5. Reliability, Profiles, and Operations
- **Runtime profiles:** `api` profile serves HTTP traffic (`@Scheduled` workers disabled); `worker` profile runs outbox polling (`FOR UPDATE SKIP LOCKED`), hold expiry, payment/refund reconciliation, analytics aggregation, export generation, ClamAV scan workers, and data retention purges (`BR-DATA-01`). Both run from the same immutable container image.
- **Database safety:** PostgreSQL connection pools sized explicitly for `api` + `worker` budgets; `spring.jpa.open-in-view=false`; `TenantTransactionInterceptor` requires an active transaction before executing `set_config('app.tenant_id', ..., true)` and fails closed otherwise.
- **Redis degradation:** Redis outage degrades public catalog caching to PostgreSQL with bounded query limits; sensitive auth/checkout rate limits fail safely (in-memory fallback bucket or strict protective threshold).
- **CI & Observability:** GitHub Actions pinned by SHA (`github-actions-advanced`), OpenAPI drift checks, Testcontainers PostgreSQL/Redis, Spring Modulith verify, SCA/SBOM/secret/container scans, Actuator restricted to internal network, Sentry with PII/secret redaction, PITR target `RPO <= 1h`, `RTO <= 4h`.
