# CommerceOS — Architecture Decision Records (ADRs)

Status: Phase 0 baseline v0.2 (reviewed & remediated) | Date: 2026-11-29

All architectural decisions below are binding for Phase 1+ implementation unless superseded by a numbered ADR. Commercial, provider, and legal assumptions marked **Provisional** require external verification before live commercial launch.

---

## ADR-001: Modular Monolith with 11 Cohesive Modules
- **Context:** The original 20-module split created excessive cross-module DTO boilerplate and circular dependency risks (`tenancy <-> billing`, `orders <-> shipping`, `catalog <-> collections`) for a solo engineer.
- **Alternatives Considered:** (a) 20 micro-modules in Spring Modulith; (b) Microservices with Kafka/REST; (c) Unstructured layered monolith.
- **Selected Approach:** Retain a single deployable **Modular Monolith** enforced by **Spring Modulith** (`ApplicationModules.verify()`) and ArchUnit, consolidated into **11 cohesive domain modules** (`identity`, `tenancy`, `catalog`, `inventory`, `customers`, `orders`, `payments`, `fulfilment`, `checkout`, `storefront`, `platformops`) plus a tiny `shared` kernel of value objects, RFC 9457 error types, and narrow SPI ports/events.
- **Rationale:** Preserves strong compile-time boundaries and future extractability while keeping a strict Directed Acyclic Graph (DAG) with zero dependency cycles and manageable cognitive load.
- **Trade-offs:** `platformops` aggregates cross-cutting SaaS operations (billing, entitlements, audit, exports, analytics, notifications/outbox); `catalog` owns product media orchestration. If a specific capability scales independently later, its interface boundary already supports extraction.
- **Verification Status:** Verified dependency graph for cycle-freedom on paper; automated verification via `ApplicationModules.verify()` scheduled in Phase 1C.
- **Consequences:** Modules never import another module's repositories or JPA entities; cross-module notifications/settlements use `shared` event records or unidirectional facade ports.

## ADR-002: Shared PostgreSQL with Dual App + RLS Isolation and `SECURITY DEFINER` Lookups
- **Context:** Multi-tenant SaaS data must remain strictly isolated even under developer query mistakes or connection pool reuse, while pre-tenant operations (domain routing, workspace selection, webhook ingress) must still resolve tenants safely.
- **Alternatives Considered:** (a) Database-per-tenant; (b) Schema-per-tenant; (c) App-level `WHERE tenant_id = ?` only; (d) App runtime role with `BYPASSRLS`.
- **Selected Approach:** Shared PostgreSQL schema with `tenant_id NOT NULL`, composite `(tenant_id, id)` foreign keys, non-owner `app_runtime` role without `BYPASSRLS`, `FORCE ROW LEVEL SECURITY` on all tenant tables, transaction-local `set_config('app.tenant_id', ..., true)` enforced inside active transactions (fail-closed if no transaction is active), and narrowly scoped `SECURITY DEFINER` lookup functions (`SET search_path = pg_catalog, public`, input-validated, `EXECUTE` granted only to `app_runtime`) for exact pre-tenant lookups. Separate global tables (`platform_*`, `tenants`, `tenant_domains`, `merchant_users`, `platform_users`, `plans`, `entitlements`, `support_grants`) never mix null `tenant_id` rows into tenant tables.
- **Rationale:** PostgreSQL `BYPASSRLS` cannot be scoped per table and defeats RLS globally; `SET LOCAL` outside transactions resets immediately under `autocommit=on`. Explicit `SECURITY DEFINER` functions give auditable, constant-surface pre-tenant lookups without sacrificing tenant RLS.
- **Trade-offs:** Every tenant-scoped request (including reads) must run inside an active Spring transaction (`@Transactional(readOnly = true)` for reads).
- **Verification Status:** Bootstrap role separation (`commerceos_admin` -> `migration_owner`, `app_runtime`, `NOLOGIN rls_lookup_owner` with `GRANT rls_lookup_owner TO migration_owner WITH INHERIT FALSE` and global `ALTER DEFAULT PRIVILEGES` overrides) verified in Phase 1B on PostgreSQL `16.15`; automated multi-tenant `FORCE RLS`, HikariCP pool reuse, and adversarial SQL tests remain scheduled for Phase 2B/2D.
- **Consequences:** `open-in-view` must remain `false`; `TenantTransactionInterceptor` fails closed if a tenant query executes without an active transaction. All future `rls_lookup_owner`-owned `SECURITY DEFINER` pre-tenant lookup functions (`resolve_verified_domain`, `list_merchant_memberships`, `resolve_staff_invitation`, `resolve_webhook_connection`) MUST enforce explicit `SET search_path = pg_catalog, public`, `REVOKE ALL FROM PUBLIC`, narrow input validation/column projections, and explicit `GRANT EXECUTE TO app_runtime` only.

## ADR-003: Identity Boundary Separation (Shopper vs Merchant vs Platform)
- **Context:** Sharing a single global `users` table across shoppers and merchants leaks customer existence across unrelated white-label brands, couples password resets across storefronts, and creates DPDP deletion blast-radius conflicts.
- **Alternatives Considered:** (a) Single global `users` table; (b) Tenant-scoped identities everywhere (breaking multi-store merchant switching).
- **Selected Approach:** Maintain three strictly separated identity pools with distinct session tables, audiences, and cookie names:
  1. `shopper_identities` (`UNIQUE(tenant_id, normalized_email)`): strictly tenant-scoped per storefront.
  2. `merchant_users` (global `normalized_email`): enables one merchant/staff user to switch between authorized tenant workspaces via explicit `X-Tenant-Id` header.
  3. `platform_users` (global, separate credentials/MFA): strictly for CommerceOS SaaS operators.
- **Rationale:** Guarantees white-label privacy and clean per-store DPDP deletion while supporting multi-tenant merchant workspace switching (`BR-TEN-02`) and operator separation (`BR-TEN-03`).
- **Trade-offs:** Three auth pools share core hashing/token/session primitives inside `identity` without sharing user rows.
- **Verification Status:** Architecture verified; cross-tenant registration/enumeration tests scheduled in Phase 2A/2B/2D.
- **Consequences:** Shoppers must register/verify separately on each merchant storefront; merchants cannot use storefront passwords to access Merchant Admin or Platform Admin.

## ADR-004: Three Frontend Apps with Consolidated Shared Packages & Proxy Cookies
- **Context:** Storefront requires public SEO/SSR and custom-domain routing; Merchant and Platform workspaces are private authenticated tools. Five separate workspace packages (`ui`, `design-tokens`, `api-client`, `types`, `validation`) add build ceremony for one developer.
- **Alternatives Considered:** (a) Single Next.js app for everything; (b) 4 apps + 5 packages; (c) 3 apps + 3 consolidated packages.
- **Selected Approach:** Keep **3 frontend applications** (`apps/storefront` Next.js SSR, `apps/merchant-dashboard` React/Vite, `apps/platform-admin` React/Vite) and **3 shared packages** (`packages/ui` including design tokens, `packages/api-client` including OpenAPI-generated TypeScript types, `packages/validation` Zod schemas). Defer marketing site out of the core app runtime until Phase 10G (static/separate marketing build). Each origin proxies `/api/*` to Spring Boot; shopper session cookies use `Path=/` (`HttpOnly`, `Secure`, `SameSite=Lax`, host-only) so Next.js SSR receives authenticated state, while Next.js BFF forwards ingress-verified canonical host via signed internal header (`X-Internal-Tenant-Host` + HMAC).
- **Rationale:** Fixes the Phase 0 `Path=/api` SSR break, protects custom-domain host resolution against spoofing, and eliminates unnecessary package boundary overhead.
- **Trade-offs:** Next.js server components must validate/forward internal tenant headers securely and disable stale per-instance persistent route caching (`cache: 'no-store'` backed by Redis/CDN surrogate purge).
- **Verification Status:** Design verified; SSR + proxy + multi-tab workspace tests scheduled in Phase 8A/9A/10C.
- **Consequences:** Merchant workspace switching uses explicit `X-Tenant-Id` request header validated on every API call so multiple browser tabs on different stores never overwrite each other's session.

## ADR-005: Merchant-Owned Payment Gateways (No Pooled Settlement) & Provider Webhook Strategies
- **Context:** CommerceOS is a white-label SaaS platform, not a marketplace or Merchant of Record. Pooled funds (e.g., Razorpay Route) trigger RBI Payment Aggregator rules, turnover thresholds, and GST Section 52 e-commerce operator TCS (0.5% / GSTR-8) obligations.
- **Alternatives Considered:** (a) Razorpay Route / pooled platform settlement; (b) Merchant-owned Razorpay credentials + Partner OAuth evaluation; (c) Stripe/multi-gateway v1.
- **Selected Approach:** Enforce **merchant-owned payment accounts** via `payment_connections` (`TEST` vs `LIVE` modes) using encrypted merchant-supplied Razorpay API credentials (`Key ID`, `Key Secret`, `Webhook Secret`) for Pilot/v1 while evaluating **Razorpay Partner OAuth (`Third-Party App`)** in parallel. SaaS subscriptions use a completely separate platform billing account and global `platform_webhook_events` inbox. For webhooks, support provider-specific `WebhookAuthenticator` strategies: raw-body HMAC-SHA256 verification for Razorpay, and constant-time `x-api-key` secret verification + API state re-verification for Shiprocket.
- **Rationale:** Aligns money flow legally with merchant Seller-of-Record positioning and avoids breaking Shiprocket webhooks (which lack raw-body HMAC signatures).
- **Trade-offs:** Merchants must obtain their own Razorpay KYC/account and configure webhook URL/secret (or authorize via Partner OAuth if approved). **Provisional:** Razorpay Partner OAuth terms and onboarding UX require provider verification before Phase 6B/10A.
- **Verification Status:** Provider technical models verified via public documentation (2026-11-29); commercial/partner account approval **unverified (Pending)**.
- **Consequences:** `shipping_connections` stores `webhook_secret_reference`; Razorpay `POST /v1/orders` timeout recovery queries `GET /v1/orders?receipt=...` before creating a duplicate order; payment gateway `POST` redirect callbacks land on a stateless handler redirecting via `303 See Other` to `GET /checkout/confirmation`.

## ADR-006: PostgreSQL Authority, Sorted Multi-Resource Locking, and Explicit Outbox
- **Context:** Inventory overselling, concurrent refund over-refunding, coupon cap races, and duplicate outbox/Spring Modulith event tables are high-risk failure modes.
- **Alternatives Considered:** (a) Redis distributed locks; (b) Spring Modulith `event_publication` + custom `outbox_events`; (c) Explicit PostgreSQL locks + single `outbox_events` table.
- **Selected Approach:** PostgreSQL is the sole authority for stock, coupons, payments, refunds, and sequences. Multi-item checkouts (including tracked add-on `component_variant_id` patches) aggregate required quantities per `inventory_id` and acquire `SELECT id FROM inventory_items WHERE tenant_id = :t AND id = ANY(:sortedIds) ORDER BY id FOR UPDATE` before conditional updates. Use a **single explicit transactional `outbox_events`** (tenant) + `platform_outbox_events` (global) table claimed by `worker` profile instances via `FOR UPDATE SKIP LOCKED` (disable schedulers on `api` profile). Use Spring Modulith strictly for module boundary enforcement and intra-transaction Spring domain events, **not** its duplicate JDBC event publication table.
- **Rationale:** Prevents multi-SKU/patch deadlocks, keeps horizontal `api` scaling safe from duplicate cron ticks, and avoids maintaining two competing outbox tables.
- **Trade-offs:** Checkout holds serialized per contested SKU; requires explicit `worker` profile deployment alongside `api`.
- **Verification Status:** Concurrency tests with `CountDownLatch` on real PostgreSQL Testcontainers scheduled in Phase 4B/5B/6A/7C.
- **Consequences:** `order_item_addons`, `cod_collections`, `refund_items`, `cancellation_requests`, and linked `replacement_orders` are mandatory schema tables.

## ADR-007: Fixed System Roles + Explicit Permission Grants for v1
- **Context:** Per-tenant mutable `roles` and `role_permissions` tables cause seed/migration drift when permissions evolve, even though v1 only needs 5 fixed roles (`OWNER`, `MANAGER`, `CATALOG`, `FULFILMENT`, `FINANCE`) plus 3 `"Separate grant"` capabilities for `MANAGER`.
- **Alternatives Considered:** (a) Full custom RBAC builder tables in v1; (b) Fixed `SystemRole` enum + explicit `extra_permissions` grants on `memberships`.
- **Selected Approach:** Model v1 permissions via a canonical `SystemRole` enum + `extra_permissions` (`text[]` or `membership_permission_grants`) on `memberships`. Custom merchant-defined roles are deferred to P1/P2.
- **Rationale:** Zero per-tenant role-seed migration drift and full compliance with the baseline permissions matrix (`FEATURE_SPECIFICATION.md` Section 5).
- **Trade-offs:** Merchants cannot invent arbitrary custom roles in v1.
- **Verification Status:** Verified against `FEATURE_SPECIFICATION.md` Section 5; automated negative RBAC matrix tests scheduled in Phase 2C.
- **Consequences:** Eliminates `roles` and `role_permissions` tenant tables from v1 DDL.

## ADR-008: Explicit Java Mapping Functions Over Mandatory Mapping Frameworks
- **Context:** `CODING_STANDARDS.md` bans Lombok by default and favors immutable Java 21 `record` DTOs. Annotation-processor mappers (`MapStruct`) add compiler/IDE configuration friction across Spring Boot 4 / JDK 21 for minimal gain.
- **Alternatives Considered:** (a) Mandatory MapStruct; (b) Reflection mappers; (c) Explicit package-private static mapper functions.
- **Selected Approach:** Use explicit, compile-checked Java mapping functions (`OrderMapper`, `ProductMapper`) inside application/API boundaries. Do not include MapStruct in the baseline build unless a justified future module proves significant boilerplate reduction.
- **Rationale:** Zero magic, full refactoring safety, trivial debugging, and faster Maven compiles.
- **Trade-offs:** Slightly more explicit constructor mapping code per DTO.
- **Verification Status:** Ready for Phase 1A bootstrap.
- **Consequences:** `MapStruct` removed from mandatory stack dependencies.

## ADR-009: Dispatch-Based GST Invoicing, Tax Rules & Credit Notes (Provisional)
- **Context:** Assigning sequential GST invoice numbers upon `PENDING_PAYMENT` order creation creates illegal gaps on abandoned checkouts. India GST also varies by merchant registration (`UNREGISTERED`, `REGULAR`, `COMPOSITION`), place of supply (`CGST+SGST` vs `IGST`), HSN/apparel slab thresholds, and post-invoice refunds (`CREDIT_NOTE`).
- **Alternatives Considered:** (a) Number invoices at checkout creation; (b) Allocate tenant fiscal sequence on dispatch (or confirmed capture where advance-payment law requires).
- **Selected Approach:** Prefer **dispatch-based sequential GST invoicing** (`SHIPPED`/handover trigger, configurable per approved tax policy if advance-receipt rules apply to specific merchants), allocating `sequence_counters` only when an immutable `INVOICE` is issued. Model `gst_registration_type`, `gstin`, `state_code` on `tenant_settings`, origin `state_code`/`postal_code` on `stock_locations`, `hsn_code` + `country_of_origin` on `products`, `tax_rules`, and `original_invoice_id` on `invoices` (`INVOICE` / `CREDIT_NOTE`).
- **Rationale:** Prevents sequence gaps from expired payments while capturing exact Indian GST & Consumer Protection E-Commerce Rules fields.
- **Trade-offs:** Requires professional CA/tax sign-off before live launch; split shipments require clear per-shipment vs consolidated invoice rules during tax review.
- **Verification Status:** **Provisional** — requires India CA/tax legal review (`R-05`) before live merchant onboarding.
- **Consequences:** `order_counters` split/clarified into order display sequence vs fiscal invoice sequence.

## ADR-010: Domain-Neutral Platform Schema with Reusable Size Guides & Generic Add-Ons
- **Context:** CommerceOS must serve arbitrary physical-goods merchants, with Kitroom (jerseys) as reference tenant—not hardcoded around football jerseys.
- **Alternatives Considered:** (a) Jersey-specific columns (`club`, `player_name`, `kit_type`) on core product tables; (b) Generic attributes + configurable add-ons + reusable size guides.
- **Selected Approach:** Represent club/country/league/season/edition/kit-type via tenant-configured **Catalog Attributes**, optional jersey print/patch rules via generic **Addon Definitions** (`TEXT`, `NUMBER`, `OPTION_COMPONENT` with configurable character sets and regexes), and **Size Guides** via reusable `size_guides` templates + optional per-product overrides.
- **Rationale:** Keeps the core SaaS schema domain-neutral while enabling Kitroom's full jersey personalization and measurement tables.
- **Trade-offs:** Merchants configure attributes/templates during onboarding (seeded automatically by Kitroom demo/starter templates).
- **Verification Status:** Verified against `PRODUCT_REQUIREMENTS.md` and `FEATURE_SPECIFICATION.md`.
- **Consequences:** `size_guides` added to `catalog` schema; zero jersey-specific column names in backend domain models or SQL tables.

## ADR-011: Late-Capture Stock & Coupon Recovery Policy
- **Context:** If a payment webhook arrives after the 15-minute checkout hold expires (`BR-INV-05`), stock and coupon reservations were already released. Another buyer may have claimed the final coupon redemption (`usage_cap`) even if stock remains available.
- **Alternatives Considered:** (a) Fail recovery if coupon cap is full; (b) Honor original captured total if stock recovers and log coupon overage.
- **Selected Approach:** On late capture (`BR-INV-05`), lock and re-check all required SKU/patch inventory; if all units are available at original price, restore the order, **honor the original captured payment total**, and record any exceeded coupon limit as an audited `overage_flag = true` redemption (`audit_logs` + metric). If any unit is unavailable (or order was already cancelled beyond recovery), mark exception and trigger an idempotent full refund.
- **Rationale:** Protects paying shoppers and merchant conversions from unnecessary refund churn on narrow coupon-race windows while keeping financial and stock invariants airtight.
- **Trade-offs:** A merchant's coupon `consumed_count` may exceed `usage_cap` in rare concurrent late-capture edges (explicitly visible in promotion audit/reports).
- **Verification Status:** Golden concurrency test required in Phase 6C.
- **Consequences:** `coupon_counters` allows audited recovery increments past `usage_cap` ONLY via the `LATE_CAPTURE_RECOVERY` path (never normal checkout).

## ADR-012: Subdomain Permanent Reservation & Storefront Custom Domain Verification
- **Context:** Allowing immediate reuse of an offboarded merchant's subdomain (`kitroom.commerceos.in`) or unverified custom domain enables customer phishing and brand impersonation.
- **Alternatives Considered:** (a) Release subdomain immediately on tenant archive; (b) Permanent reservation with formal ownership recovery.
- **Selected Approach:** Permanently reserve previously active/verified merchant subdomains (`reserved_subdomains` / retained `tenants.slug` lock) against reuse by unrelated signups. Reclaiming a reserved subdomain requires a formal documented ownership recovery workflow (legal entity/domain/KYC proof + platform admin approval + audit log). Custom domains require DNS TXT challenge proof (`challenge_hash`), On-Demand TLS verification (`ask` endpoint or Cloudflare for SaaS), and periodic domain ownership re-checks.
- **Rationale:** Eliminates subdomain takeover and brand impersonation risks.
- **Trade-offs:** Reserved slugs accumulate permanently in the platform index.
- **Verification Status:** Test cases defined for Phase 10C.
- **Consequences:** Tenant offboarding/archival deletes PII per retention policy without freeing `tenants.slug` to public self-signup.

## ADR-013: Local Dev Media/Storage (ClamAV + MinIO), Indian Cloud Region & Abstract Email
- **Context:** Production upload quarantine/malware scanning (`SECURITY_ARCHITECTURE.md` L37), S3 object storage, India data/latency locality, and transactional email sending had unspecified concrete backing services.
- **Alternatives Considered:** (a) Skip local AV scanning; (b) Send from unverified merchant domains; (c) Explicit local parity + abstract ports.
- **Selected Approach:** Use **MinIO** (S3-compatible) + **ClamAV** sidecar in Docker Compose for local development and CI integration tests; **S3-compatible object storage** in production hosted in an **Indian cloud region** (e.g., AWS `ap-south-1` Mumbai or equivalent DPDP-friendly region); and an abstract `EmailProviderPort` sending v1 transactional notifications from a **verified platform sending domain** (`"<StoreName>" <noreply@mail.commerceos.in>`) with `Reply-To` set to the merchant's verified support email.
- **Rationale:** Guarantees local-to-prod storage/security parity, low Indian shopper latency, and high email DMARC/SPF deliverability without blocking onboarding on merchant DNS DKIM setup.
- **Trade-offs:** ClamAV container adds ~1–1.5 GB RAM locally (configurable via Compose `media-scan` profile or lightweight mock strictly in unit tests, real ClamAV in Compose/CI staging).
- **Verification Status:** Local Docker Compose verified in Phase 1B (`pgsty/silo:RELEASE.2026-11-12T00-00-00Z@sha256:c20d112390b9a9ce8c11b8af95ad35bcaa62f4759663c09c936cd8d2b511f329`, PGSTY/Pigsty community-maintained `GNU AGPLv3` MinIO fork selected strictly for local/CI S3 compatibility after upstream `minio/minio` images were archived/removed from Docker Hub and auth-gated on Quay in late 2025; private `commerceos-quarantine`/`commerceos-media` buckets; optional `media-scan` profile `clamav/clamav:1.5.5-debian13-slim@sha256:85f35b3eee903dbd96c5ca250c5aa13d230d97987c0f876f7d46f001f9414239` internal-only `commerceos_net` `3310/tcp` verified with EICAR detection).
- **Host vs Compose Access & Production Distinction:** Future backend containers inside `commerceos_net` reach ClamAV at `clamav:3310`; host-run local dev servers requiring live scanning must opt into a loopback-only `127.0.0.1:3310:3310` Compose override or run containerized on `commerceos_net` (never public `0.0.0.0:3310`). Local `pgsty/silo` storage is strictly for development/CI parity; production Indian-region S3 object storage (`ap-south-1` or DPDP-friendly managed S3) remains unselected and unapproved pending infrastructure vendor evaluation (`R-07`). Phase 3B media upload & derivative processing pipeline not yet implemented.
- **Consequences:** Custom merchant DKIM sending deferred to P1/P2.

## ADR-014: Java 21 LTS and Spring Boot 4.x Target with Documented Spring Boot 3.5.x Fallback Rule
- **Context:** Spring Boot `4.x` introduces Jakarta EE 11, Hibernate 7, and **Jackson 3** (`tools.jackson.*`). Target compatible versions (`Spring Modulith 2.x`, `springdoc-openapi >= 3.1.x`, Flyway, Testcontainers) plus future third-party Java SDKs (e.g., Razorpay Java SDK, AWS S3 SDK, Sentry Spring starter) required runtime/transitive compatibility verification starting at Phase 1A bootstrap on **Java 21 LTS**.
- **Alternatives Considered:** (a) Target Spring Boot 3.5 LTS unconditionally; (b) Target Spring Boot 4.x blindly; (c) Target Java 21 LTS + Spring Boot 4.x with a hard Phase 1A compatibility gate and explicit 3.5.x fallback path.
- **Selected Approach:** Target **Java 21 LTS** and **Spring Boot `4.2.0`** verified in Phase 1A alongside **Spring Modulith `2.2.0`**, **Springdoc OpenAPI `3.2.1`**, **Flyway `12.11.0`**, **Hibernate `7.4.15.Final`**, **Jackson `3.1.8`**, **PostgreSQL JDBC `42.7.14`**, and **Testcontainers `2.0.5`**. Retain the **Spring Boot 3.5.x LTS** fallback rule (documented via an updated ADR rather than fragile hacks) only if later phases uncover an unresolvable conflict with future external SDKs (e.g., Razorpay, S3, Sentry).
- **Rationale:** Keeps the verified Spring Boot `4.2.0` baseline while preserving a disciplined rollback rule for later external SDK phases.
- **Trade-offs:** Requires Java 21 LTS locally/CI and per-phase integration checks as external SDKs are introduced in Phases 3B, 6B, and 1D/11.
- **Verification Status:** **Verified passing in Phase 1A (2026-11-29)** — `./mvnw clean verify` (`BUILD SUCCESS`, `Tests run: 2, Failures: 0, Errors: 0, Skipped: 0`) passed on Eclipse Temurin JDK `21.0.13.1` LTS with Spring Boot `4.2.0`, Spring Modulith `2.2.0` (`ApplicationModules.verify()`), Springdoc `3.2.1`, Flyway `12.11.0`, Hibernate `7.4.15.Final`, Jackson `3.1.8`, and Testcontainers `2.0.5` (`postgres:16-alpine`), plus non-root Docker build (`eclipse-temurin:21.0.13.1_2-jdk/jre-alpine-3.23`).
- **Consequences:** Core Spring Boot `4.2.0` stack is confirmed; no fallback to Spring Boot `3.5.x` is needed for Phase 1A.

## ADR-015: Phased Release Gates — Assisted Pilot vs Full Commercial v1
- **Context:** Attempting to build full self-serve billing, theme builder, custom domains, marketing site, and 3 UI apps simultaneously in 22 solo weeks risks big-bang integration failure.
- **Alternatives Considered:** (a) Single v1 launch gate; (b) Explicit **Assisted Pilot Gate** preceding **Full Commercial v1 Gate**.
- **Selected Approach:** Formalize two distinct production release gates in `DEVELOPMENT_ROADMAP.md`:
  - **Assisted Pilot Gate:** Full security/tenant isolation, core commerce invariants (catalog, inventory, pricing/tax, checkout, Razorpay merchant keys, Shiprocket/manual fulfilment, refunds/returns, basic GST/legal invoices, backup/restore, monitoring), operated for 1–3 assisted merchants with manual invoicing/onboarding support.
  - **Full Commercial v1 Gate:** Adds self-service onboarding, theme draft/preview/publish/rollback, custom domain DNS/TLS automation, SaaS subscription billing & entitlement enforcement, platform admin operational tooling, load/ZAP gates, and full P0 checklist sign-off.
- **Rationale:** Validates real merchant demand and live payment/fulfilment operations earlier without ever relaxing security or financial invariants.
- **Trade-offs:** Self-service SaaS billing and custom domain automation follow pilot validation rather than blocking initial live merchant learning.
- **Verification Status:** Formalized in `DEVELOPMENT_ROADMAP.md` v0.2.
- **Consequences:** Assisted Pilot NEVER bypasses RLS, webhook verification, atomic stock locks, or backup/restore gates.

## ADR-016: Constrained Storefront Themes & WCAG 2.2 AA Token Baseline
- **Context:** `DESIGN_SYSTEM.md` token `border-strong` (`#A1A1AA`) measured **2.45:1** on `#FAFAF8` and **2.56:1** on `#FFFFFF`, failing WCAG 2.2 AA SC `1.4.11` (`>= 3.0:1`), and light merchant accents could break link/focus contrast.
- **Alternatives Considered:** (a) Leave `#A1A1AA`; (b) Allow arbitrary CSS overrides; (c) Tighten accessible token defaults + constrain merchant customization.
- **Selected Approach:** Set `border-strong` to `#85858E` (verified `3.33:1`–`3.66:1` across all 7 surfaces), restrict `text-subtle` (`#71717A`) to pure `#FFFFFF`/`#FAFAF8` surfaces (`text-muted` `#52525B` elsewhere), separate merchant-configurable `accent`/`on-accent` (solid fills) from protected `accent-ink`/`focus` (`#2563EB`/`#171717`), and prohibit arbitrary merchant JS/CSS/HTML in v1.
- **Rationale:** Enforces WCAG 2.2 AA mathematically across arbitrary merchant brand colors without sacrificing quiet editorial aesthetics.
- **Trade-offs:** Merchants cannot inject custom code or low-contrast link colors.
- **Verification Status:** Contrast ratios mathematically verified via WCAG relative luminance script (2026-11-29).
- **Consequences:** Automated axe + manual keyboard/screen-reader QA gates remain mandatory in Phase 8G/11D.

## ADR-017: Defer Assisted Pilot Production Validation Until SaaS Productization Is Complete
- **Date:** 2026-12-28 | **Status:** Owner-approved (`Option B`) — amends execution sequencing of `ADR-015` without removing or weakening any release gate.
- **Context:**
  - Milestone III (`Phases 8A–8G` Storefront and `Phases 9A–9G` Merchant Dashboard) is engineering-complete (`e8e85f2`, CI `52104797190` `5/5`).
  - Phase `10P` engineering preparation is complete through `10P.4A` (`7295980`, CI `52252139834` `5/5`), delivering `application-prod.yml`, `MigrationRunnerMain`, internal Prometheus/worker observability, hardened containers, backup/restore scripts, isolated deployment rehearsal, and production artifact CI checks.
  - Actual production cloud infrastructure has not been purchased or provisioned (`R-07`), real external provider verification (`R-03`, `R-04`, `EMAIL-01`) remains incomplete, India CA/legal review (`R-05`) remains open, and actual pilot merchant acceptance (`R-02`) remains incomplete.
  - Building temporary assisted-pilot workarounds for `PROV-01` (temporary operator provisioning CLI/API) and `ENT-01` (temporary `pilot_entitlement_grants` schema/checker) would duplicate and overlap directly with permanent `Phase 10A` self-service provisioning and `Phase 10E` runtime entitlement enforcement.
- **Alternatives Considered:** (a) Implement temporary assisted-pilot provisioning and `pilot_entitlement_grants` workarounds and pause engineering until cloud infrastructure, providers, legal review, and a pilot merchant are procured; (b) Complete permanent SaaS productization (`Phases 10A–10G`) locally under full CI/PostgreSQL verification first, then execute authorized production deployment and the actual Assisted Pilot (`Remaining 10P`) before `Phases 11A–11E`.
- **Selected Approach (Decision):** The project owner, Aditya, has explicitly approved **Option B**: complete SaaS productization (`10A–10G`) locally before performing actual production deployment and Assisted Pilot validation (`Remaining 10P`), reordering execution without removing any required phase:
  ```text
  Completed Milestones 0–III
      ↓
  Completed 10P.1–10P.4A engineering preparation
      ↓
  10A — Self-service onboarding and provisioning
      ↓
  10B — White-label themes
      ↓
  10C — Domains and TLS
      ↓
  10D — SaaS billing
      ↓
  10E — Entitlements and restricted mode
      ↓
  10F — Platform administration
      ↓
  10G — Marketing and help
      ↓
  Remaining 10P — Authorized production deployment and actual Assisted Pilot
      ↓
  11A–11E — Hardening and commercial release
  ```
- **Rationale:** Eliminates throwaway provisioning and entitlement code, maintains uninterrupted high-rigor engineering progress on permanent Milestone V architecture, and ensures the eventual live Assisted Pilot exercises the real self-service onboarding, domain, billing, entitlement, and platform-admin stack.
- **Trade-offs:** External production acceptance for `10A–10G` capabilities that depend on live email (`EMAIL-01`), public DNS/CA TLS (`TLS-01`), or live platform Razorpay billing (`R-03`) remains pending until authorized production infrastructure and provider activation occur in `Remaining 10P`.
- **Verification Status:** Recorded and active starting Checkpoint `10A.0` (`PHASE_10A0_ROADMAP_DEFERRAL_RECORDED`).
- **Consequences:**
  - Permanent `Phase 10A` self-service provisioning replaces the temporary assisted-pilot provisioning CLI/API proposal (`PROV-01` remains open until `10A` passes acceptance).
  - Permanent `Phase 10E` entitlement enforcement replaces the temporary `pilot_entitlement_grants` proposal (`ENT-01` and `FailClosedEntitlementChecker` remain fail-closed until `10E` passes acceptance).
  - Existing `10P.1–10P.4A` production readiness artifacts, runbooks, and CI checks remain authoritative and valid.
  - Actual cloud infrastructure, DNS, KMS, email sender, and live provider activation remain pending owner authorization.
  - The real Assisted Pilot (`>= 1` real merchant completing live sale, dispatch invoice, and refund/exception rehearsal on Indian-region infrastructure with managed PITR `RPO <= 1h` / `RTO <= 4h` and legal/CA approval) remains a mandatory prerequisite for Commercial v1 (`11E`) — deferred, never waived.
  - Local engineering verification never substitutes for actual production validation.
