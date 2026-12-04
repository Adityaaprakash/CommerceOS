# CommerceOS — Phase 5A Sign-Off (Pricing & India GST Tax Engine)

- **Status:** **PHASE 5A ENGINEERING GATES PASSED — MANUAL BRANCH PROTECTION REQUIRED**
- **Implementation Checkpoint:** `1211b5eb1253feec621b822f2010df6f6b31875f` (CI Run [`47262885801`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/47262885801): `5/5` `success` — `Workflow, Secret & Repo Hygiene` `144806421473`, `OpenAPI Contract & Client Drift` `144806421513`, `Frontend Quality, Types, Tests & Build` `144806421377`, `Backend Quality & PostgreSQL Tests` `144806421023`, `SCA, SBOM & Container Security` `144808643382`)
- **Base Phase 4 Checkpoints:** Implementation `e391bafa2368fc7fb2ce67a4b448162cef9d41e4` (CI [`47069164666`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/47069164666) `5/5` `success`) / Closure `ba5497fb7c56b33254b50e41e8398a63a0c0bad8` (CI [`47070981174`](https://github.com/Adityaaprakash/CommerceOS/actions/runs/47070981174) `5/5` `success`)
- **Branch / Governance:** `main` (`protected: false`; manual owner branch protection required)
- **Date:** `2026-12-04`

---

## 1. Architecture, Module Boundaries & Key Engineering Decisions

| Domain Area | Implemented Contracts & Components | Verified Boundaries & Guarantees |
|---|---|---|
| **Module Ownership (`checkout`, `tenancy`, `catalog`)** | Preserved the 11+1 Spring Modulith DAG (`ApplicationModules.verify()` + ArchUnit `1.5.1`). `checkout` exports `checkout :: application` (`PricingCalculator`, `PricingModels`, `TaxRuleService`, `TaxRuleDtos`) and `checkout :: domain` (`PurePricingEngine`, `PricingDomainModels`, `PlaceOfSupplyPolicy`, `TaxRuleMatcher`, `TaxRule`, `TaxRuleStatus`, `TaxRuleInputPolicy`, `PricingMoneyArithmetic`, `LargestRemainderAllocator`). `tenancy` owns `IndiaStateCode`, `GstinValidator`, `TenantSettingsService`, `MerchantSettingsController`. | Zero dependency cycles; zero new top-level module created; zero premature `coupons`, `carts`, `checkout_quotes`, `orders`, or `shipments` tables (`5B`–`7E`). |
| **Database Schema & Isolation (`V032`)** | Forward-only `V032__pricing_tax_rules_and_gst_settings.sql` (pure LF, 3,613 bytes): adds `tenant_settings.version bigint NOT NULL DEFAULT 1` (`chk_tenant_settings_version >= 1`) plus `chk_tenant_settings_gstin_format`, `chk_tenant_settings_registered_state_code`, and `chk_tenant_settings_gst_mode_consistency`; creates `public.tax_rules` with partial unique index `uk_tax_rules_active_exact`, lookup index `idx_tax_rules_tenant_lookup`, keyset index `idx_tax_rules_tenant_created`, `ENABLE`/`FORCE ROW LEVEL SECURITY`, `PUBLIC` revoked, and strict `SELECT, INSERT, UPDATE` grants to `app_runtime`. | All prior migrations `V001`–`V031` untouched (`32` total); `36/36` tenant-scoped tables enforce `FORCE RLS`; zero `DELETE` grant on `tax_rules` (`DRAFT`/`ACTIVE` rules deactivate to `ARCHIVED`). |
| **Server-Authoritative Pricing (`PricingCalculator`)** | `AuthoritativePricingService` executes inside `TenantTransactionExecutor.executeInTenantRepeatableReadTransaction` (`PROPAGATION_REQUIRED`, PostgreSQL `ISOLATION_REPEATABLE_READ`, `readOnly = true` standalone; joins active outer TX when nested for Phase `6A`) without side effects or inventory holds. Resolves tenant status/tax settings (`TenantDirectory.findTaxSettings`), active stock-location origin state (`InventoryReadFacade`), owned customer delivery address (`CustomerReadFacade`), batched catalog configuration/pricing (`CatalogReadFacade.resolveConfigurationsForPricing`), and active tenant rules (`TaxRuleJdbcRepository`), passing immutable values into side-effect-free `PurePricingEngine.calculate`. | Zero client-supplied prices, tax rates, or overrides accepted; single coherent MVCC snapshot preserved under concurrent settings/rule commits. `compareAtPaise` ignored; `OPTION_COMPONENT` add-ons charge bound `addon_definitions.price_paise` once without double-charging `component_variant.price_paise`; `NUMBER` leading zeros (`"07"`) preserved; `MERCHANT_PREVIEW` allows `DRAFT` and returns `authoritative = false`. |
| **India GST Modes & Place of Supply (`PlaceOfSupplyPolicy`)** | `UNREGISTERED` computes `0` GST (`UNREGISTERED_ZERO`, `SupplyType.NOT_APPLICABLE`, preserves displayed selling price). `COMPOSITION` computes `0` customer-facing GST (`COMPOSITION_BILL_OF_SUPPLY`) for intra-state supply and fails closed (`422 UNSUPPORTED_TAX_SCENARIO`) on inter-state outward goods supply (`CGST Act Sec 10(2)(c)`). `REGULAR` verifies non-null matching `registeredStateCode`, GSTIN prefix, and active stock location state, distinguishes `SGST` (states + legislature UTs `01`/`07`/`34`) vs `UTGST` (non-legislature UTs `04`/`26`/`31`/`35`/`38`) on intra-state supplies and `IGST` on inter-state supplies, and fails closed on `97 OTHER_TERRITORY`. | Origin/destination state codes normalize cleanly between 2-digit GST codes (`"29"`) and 2-letter codes (`"KA"`) including legacy aliases (`OR`->`OD`, `DD`->`DH`, `TG`->`TS`, `UT`->`UK`). |
| **Rounding, Discounts & Determinism** | `PricingMoneyArithmetic` enforces checked integer paise arithmetic (`Math.*Exact`, `0 <= paise <= 9_007_199_254_740_991L`) and `BigDecimal` `RoundingMode.HALF_UP`. `LargestRemainderAllocator` allocates eligible order-level discounts using exact `BigInteger` rational remainders with ascending `lineId` tie-breaking, independent of input line ordering. Line GST extracts taxable amount for inclusive prices or adds tax for exclusive prices, splitting intra-state `cgst = round_HALF_UP(totalTax / 2)` and `sgstOrUtgst = totalTax - cgst`. | Exact paise reconciliation (`totalTaxableAmount + totalGst == finalPayableAmount`) holds across all inputs; verified across Golden Vectors A–V and 1,000 seeded randomized + shuffled-order property cases. |
| **Merchant Configuration APIs, Concurrency & Audits** | `GET/PATCH /api/v1/merchant/settings` (`OWNER` only: `STORE_SETTINGS_MANAGE` + `TAX_MANAGE`) and `GET/POST /api/v1/merchant/tax-rules`, `GET/PATCH /api/v1/merchant/tax-rules/{taxRuleId}` (`OWNER`/`TAX_MANAGE`) enforce `If-Match` optimistic locking (`412`), `Cache-Control: no-store`, `CheckoutCursorCodec` HMAC pagination (`400` on tamper/mismatch), sorted canonical bucket advisory locks (`pg_advisory_xact_lock`) against overlap intervals (`409 CONFLICT`), forward-only immutability on already-effective `ACTIVE` rules (including blocking reopening already-expired rules), and `AuditRecorder` diffs with masked GSTINs. | All 8 concurrency race/rollback scenarios + deterministic `REPEATABLE READ` latch snapshot consistency race, Phase 6A outer write TX compatibility, and archive-vs-create race passed across `5/5` consecutive stress iterations (`4/4` tests per iteration) with `0` SQLSTATE `40P01` deadlocks. |

---

## 2. Pre-Pilot India Legal & Statutory Review Boundaries (`R-05`)

The technical engine isolates statutory tax interpretations cleanly behind configuration and explicit fail-closed boundaries pending CA / legal sign-off (`R-05`) prior to Phase `10P` live customer orders:

1. **Composition Scheme Inter-State Outward Supply (`CGST Act Sec 10(2)(c)`):** Implemented as fail-closed (`422 UNSUPPORTED_TAX_SCENARIO`) when a `COMPOSITION` tenant sells across state lines, while intra-state emits `0` GST (`COMPOSITION_BILL_OF_SUPPLY` Bill of Supply). Legal/CA review must confirm whether any exempt interstate service/supply exception applies.
2. **Place of Supply Determination Model (Goods B2C / Ship-to State):** v1 uses merchant single active warehouse origin state (`stock_locations.state_code` consistent with `tenant_settings.registered_state_code`) vs delivery destination state (`customer_addresses.state_code` / `destinationStateCode`) per IGST Act Sec 10(1)(a). Bill-to/Ship-to (`Sec 10(1)(b)`) or multi-warehouse routing remains outside v1 scope until Phase 7+/multi-warehouse support.
3. **`OTHER_TERRITORY` (`97`) & Reverse Charge / Cess:** Special/offshore `97 OTHER_TERRITORY` fails closed (`422 UNSUPPORTED_TAX_SCENARIO`), and v1 assumes standard forward-charge GST without compensation cess or reverse-charge B2B overrides.
4. **Apparel & Footwear Price-Band HSN Thresholds (e.g., `61xx`/`62xx` ₹1,000 or post-Council rate changes):** Engine matches configured tenant rules on `[minUnitPricePaise, maxUnitPricePaise]` using `configuredUnitPrice` (`base + add-ons`) rather than hardcoding statutory HSN rates; merchants/CA review configured rule tables (`tax_rules`).
5. **Advance Receipts vs. Dispatch Invoicing (`ADR-009` / Credit Notes `7A`/`7C`):** Phase 5A computes tax deterministically for quotes/checkout and preserves immutable `TaxRuleSnapshot` & `TaxBreakdown` records ready for Phase `7A` dispatch sequential GST invoices and Phase `7C` linked GST Credit Notes, subject to `R-05` statutory sign-off.
6. **GSTIN Verification Level:** `GstinValidator` validates 15-character uppercase format, valid Indian GST state prefix (excluding `97`), and mod-36 check digit offline without external GSTN portal lookup (`R-05` operational onboarding verification).

---

## 3. Database, Persistent Upgrade & Verification Evidence

- **Full Backend Verification (`mvnw -f apps/backend/pom.xml -B -ntp clean verify`):** **`370/370`** tests passed across **`53` suites** (`0` failures, `0` errors, `0` skipped), `0` Checkstyle violations, `428` Java + `7` format Spotless files clean, `ModuleArchitectureTests` (`2/2` — Spring Modulith `ApplicationModules.verify()` + ArchUnit `1.5.1`), `OpenApiContractSyncTest` (`1/1`), `PostgresRolesAndFlywayIntegrationTest` (`7/7`, `32` migrations), `PostgresRlsAndContextIsolationIntegrationTest` (`39/39`, `36` `FORCE RLS` tables), `CatalogMigrationUpgradeIntegrationTest` (`1/1`, `V031 -> V032`), CycloneDX SBOM `apps/backend/target/bom.json` (`181` components).
- **Concurrency Stress Verification:** **`5/5`** consecutive iterations of `TaxConfigurationConcurrencyIntegrationTest` (`4/4` tests per iteration, covering Scenarios 1–8 + `CountDownLatch` `REPEATABLE READ` snapshot barrier + outer write TX compatibility + archive-vs-create race) passed cleanly with zero SQLSTATE `40P01` deadlocks.
- **Closure Audit A–J Remediations & Calendar Drift Permanence:**
  - **Audit A (Calendar Drift Elimination):** `resolve_staff_invitation` (`V010`) checks `si.expires_at > now()`, whereas `TenantIsolationSuite` harnesses injected frozen `Clock` instances anchored to `2026-11-30`/`2026-12-01` (which expire 72h later). Added `IsolationTestSupport.currentTestSecond()` + `TenantIsolationSuite.resetTransientHarnessState()`, migrated all `19` integration suites (covering Phases 1C–5A) to `currentTestSecond()`/`suite.clock()` relative clocks, removed `2026-11-30` literal in `AuthPoolSessionCsrfIntegrationTests`, and added explicit 24h verification / 20m reset expiry tests in `AuthMfaRecoveryRateLimitIntegrationTests` without altering production TTLs.
  - **Audit B (MVCC Snapshot Consistency):** Added `TenantTransactionExecutor.executeInTenantRepeatableReadTransaction` (`ISOLATION_REPEATABLE_READ`, `readOnly = true` standalone; joins active compatible outer TX cleanly when nested for Phase `6A`) and switched `AuthoritativePricingService.calculate` to it; verified deterministically via barrier race test.
  - **Audit D (Expired Rule Immutability):** Closed `clearEffectiveTo` reopen bypass on already-expired `ACTIVE` tax rules (`effectiveTo <= now`) in `TaxRuleInputPolicy.assertEffectiveEndNotRetroactive` (`409 INVALID_TRANSITION`).
  - **Audit H / Phase 5B Compatibility:** Added explicit Vector `T`/`U`/`V` coverage, `MAX_SAFE_PAISE` arithmetic overflow + Jackson 3 integer JSON round-trip assertions (`PricingAndGstDomainUnitTests` `6/6`), and partial settings preservation + add-on price-band threshold + Phase `5B` mixed-eligibility cart allocation tests (`TaxRuleAndPricingIntegrationTest` `7/7`).
- **Workspace & Contract Gates:** `pnpm openapi:generate` + `pnpm openapi:check` passed (zero drift); `pnpm format:check`, `pnpm peers check`, `pnpm typecheck`, `pnpm lint`, `pnpm test` (`19/19` Vitest tests across `6` suites), `pnpm build` (`6` workspace packages), and `pnpm audit --audit-level=high` (`0` vulnerabilities) all passed sequentially.
- **Persistent Compose PostgreSQL Upgrade (`V031 -> V032`):**
  - Pre-upgrade backup written outside repo: `%TEMP%\commerceos-v031-backup.sql` (`239,589` bytes; `MIGRATIONS_BEFORE=31`, `FORCE_RLS_BEFORE=35`, `TENANTS_BEFORE=2`, `PRODUCTS_BEFORE=2`, `SETTINGS_BEFORE=2`).
  - `RUN_1` (`commerceos-backend-0.1.0-SNAPSHOT.jar --spring.profiles.active=local --server.port=18080`): migrated `031 -> 032` (`00:00.167s`), started cleanly in `15.72s`.
  - `RUN_2` (idempotent restart): validated `32` migrations, logged `Schema "public" is up to date. No migration necessary.`, started in `14.837s`, returned `GET /actuator/health` HTTP `200` (`{"groups":["liveness","readiness"],"status":"UP"}`) and `GET /actuator/health/liveness` HTTP `200`.
  - Post-upgrade schema check: `MIGRATIONS_AFTER=32`, `FORCE_RLS_AFTER=36`, `TENANTS_AFTER=2`, `PRODUCTS_AFTER=2`, `SETTINGS_AFTER=2` (`NULL_VERSION=0`, `MIN_VERSION=1`), `TAX_RULES_COUNT=0`, `TAX_RULES_PRIVS=INSERT,SELECT,UPDATE` (zero `DELETE`/`TRUNCATE`).
- **Operational & CI Hygiene:** `CRLF_SQL_SH_COUNT=0`, `apps/backend/mvnw` mode `100755`, `git diff --check` clean. Local `clamav` container remains stopped intentionally (`3.5 GiB` Docker VM budget). `gitleaks`, `actionlint`, and `trivy` are not installed on local Windows `PATH` and run cleanly in remote GitHub Actions CI upon push.

---

## 4. Phase 5A Acceptance Matrix (`5A-01`–`5A-146`)

| ID | Requirement | Status | Implementation & Verification Evidence |
|---|---|---|---|
| `5A-01` | Verified Phase 4 closure baseline inspected | PASS | Verified `e391baf` / `ba5497f`, clean working tree on `main`, `31` migrations / `35` `FORCE RLS` baseline |
| `5A-02` | Existing shared `Money` INR integer paise reused | PASS | `Money.java`, `PricingMoneyArithmetic`, `PricingDomainModels`, zero duplicate Money classes |
| `5A-03` | Existing tenant transaction infrastructure reused | PASS | `AuthoritativePricingService`, `TaxRuleService`, `TenantSettingsService` use `TenantTransactionExecutor` |
| `5A-04` | Existing authorization infrastructure reused | PASS | `MerchantAuthorizationGuard` (`STORE_SETTINGS_MANAGE`, `TAX_MANAGE`) enforced on HTTP & service layer |
| `5A-05` | Existing audit infrastructure reused | PASS | `AuditRecorder` (`TENANT_SETTINGS_UPDATED`, `TAX_RULE_CREATED`, `TAX_RULE_UPDATED`, `TAX_RULE_ARCHIVED`) |
| `5A-06` | Existing cursor and request header utilities reused | PASS | `KeysetCursorCodec` (`CheckoutCursorCodec`) and `TenantRequestHeaders` reused |
| `5A-07` | Existing 11+1 module dependency DAG preserved | PASS | Pricing/tax rules placed cleanly in `checkout`; GST settings/states in `tenancy`; `ModuleArchitectureTests` `2/2` |
| `5A-08` | Checkout named interfaces exposed cleanly | PASS | `checkout/application/package-info.java` (`@NamedInterface("application")`), `checkout/domain/package-info.java` (`@NamedInterface("domain")`) |
| `5A-09` | Prior migrations `V001`–`V031` untouched | PASS | `PostgresRolesAndFlywayIntegrationTest` & persistent Compose `DbValidate` (`32` migrations valid) |
| `5A-10` | Zero floating-point monetary types or calculations | PASS | Integer `long` paise (`Money`) + `BigDecimal` `HALF_UP` + `BigInteger`; SQL `bigint`/`integer` only |
| `5A-11` | Flyway `V032` migration authored | PASS | `V032__pricing_tax_rules_and_gst_settings.sql` forward-only DDL executed as `migration_owner` |
| `5A-12` | Optimistic `tenant_settings.version` added | PASS | `version bigint NOT NULL DEFAULT 1` + `chk_tenant_settings_version >= 1`; persistent DB `MIN_VERSION=1, NULL_VERSION=0` |
| `5A-13` | `tenant_settings` GSTIN format CHECK enforced | PASS | `chk_tenant_settings_gstin_format` enforces normalized 15-char GSTIN regex when non-null |
| `5A-14` | `tenant_settings` registered state code CHECK enforced | PASS | `chk_tenant_settings_registered_state_code` enforces uppercase trimmed code |
| `5A-15` | `tenant_settings` GST mode consistency CHECK enforced | PASS | `chk_tenant_settings_gst_mode_consistency` blocks GSTIN when `UNREGISTERED` |
| `5A-16` | `tax_rules` persistence schema implemented | PASS | `V032` creates `tax_rules` with `tax_class`, `hsn_code`, `min_unit_price_paise`, `max_unit_price_paise`, `gst_rate_bps`, `effective_from`, `effective_to`, `status`, `version` |
| `5A-17` | Zero-rate DB CHECK for `EXEMPT` / `ZERO_RATED` | PASS | `chk_tax_rules_zero_rate_classes` enforces `gst_rate_bps = 0` for `EXEMPT` & `ZERO_RATED` |
| `5A-18` | Exact duplicate active tax rule index enforced | PASS | `uk_tax_rules_active_exact` partial unique index prevents duplicate active exact tuples |
| `5A-19` | Tenant lookup and keyset pagination indexes created | PASS | `idx_tax_rules_tenant_lookup` and `idx_tax_rules_tenant_created` created in `V032` |
| `5A-20` | `tax_rules` RLS and FORCE RLS enabled | PASS | `ENABLE` & `FORCE ROW LEVEL SECURITY` verified across all `36` tenant tables |
| `5A-21` | Runtime DB privileges restricted on `tax_rules` | PASS | `PUBLIC` revoked; `app_runtime` holds strictly `SELECT, INSERT, UPDATE` (`TAX_RULES_PRIVS=INSERT,SELECT,UPDATE`) |
| `5A-22` | SQL LF line ending compliance | PASS | `CRLF_SQL_SH_COUNT=0` across `apps` & `infrastructure` |
| `5A-23` | Canonical India State & UT GST registry implemented | PASS | `IndiaStateCode` maps all 2-digit GST codes, 2-letter codes & aliases (`OR`/`DD`/`TG`/`UT`) |
| `5A-24` | UT with vs without legislature distinction enforced | PASS | `isUtgstJurisdiction()` true for `04`/`26`/`31`/`35`/`38` (`UTGST`); false for `01`/`07`/`34` (`SGST`) |
| `5A-25` | Special `97 OTHER_TERRITORY` handled fail-closed | PASS | `isOtherTerritory()` rejected in `GstinValidator` & `PlaceOfSupplyPolicy` (`UNSUPPORTED_TAX_SCENARIO`) |
| `5A-26` | 15-character GSTIN format & prefix validation | PASS | `GstinValidator.normalizeAndValidate` validates pattern and supported India state prefix |
| `5A-27` | GSTIN mod-36 check digit verification | PASS | `GstinValidator.computeCheckDigit` verifies 15th char; invalid checksum rejected (`TaxRuleAndPricingIntegrationTest`) |
| `5A-28` | GSTIN masking helper for logs and audits | PASS | `GstinValidator.maskGstin` masks middle 10 chars in `TenantSettingsService` audit diffs |
| `5A-29` | Tenant tax settings directory contract exposed | PASS | `TenantDirectory.findTaxSettings` reads `gstRegistrationType`, `gstin`, `registeredStateCode`, `taxInclusivePricing`, `version` |
| `5A-30` | Merchant settings read endpoint implemented | PASS | `GET /api/v1/merchant/settings` returns DTO with `ETag` and `Cache-Control: no-store` |
| `5A-31` | Merchant settings `If-Match` optimistic locking | PASS | `PATCH /api/v1/merchant/settings` enforces `If-Match`, returning `412 PRECONDITION_FAILED` on missing/stale ETag |
| `5A-32` | `REGULAR` / `COMPOSITION` GSTIN & state match enforced | PASS | `TenantSettingsService` requires valid GSTIN and `registeredStateCode` matching GSTIN 2-digit prefix |
| `5A-33` | `UNREGISTERED` clears/blocks GSTIN retention | PASS | `TenantSettingsService` requires `clearGstin=true` or null `gstin` when switching to `UNREGISTERED` |
| `5A-34` | `OWNER`-only RBAC on `/api/v1/merchant/settings/**` | PASS | Requires both `STORE_SETTINGS_MANAGE` & `TAX_MANAGE`; `MANAGER`/`FINANCE`/`CATALOG`/`FULFILMENT` denied `403` |
| `5A-35` | Audited GST settings mutations | PASS | `TENANT_SETTINGS_UPDATED` recorded via `AuditRecorder` with masked GSTIN |
| `5A-36` | Tax rule status model implemented | PASS | `TaxRuleStatus`: `DRAFT`, `ACTIVE`, `ARCHIVED` |
| `5A-37` | 4/6/8-digit HSN code normalization preserving leading zeros | PASS | `TaxRuleInputPolicy.normalizeHsnOrNull` delegates to `CatalogInputPolicy.normalizeHsnCode` |
| `5A-38` | Price band bounds & `max >= min` validation | PASS | `TaxRuleInputPolicy` enforces `0 <= min <= MAX_SAFE_PAISE` and `max >= min` |
| `5A-39` | GST rate bounds & `EXEMPT`/`ZERO_RATED` `0` rule enforced | PASS | `0..10_000` bps and `gstRateBps == 0` for `EXEMPT`/`ZERO_RATED` in domain & DB |
| `5A-40` | Half-open `[effectiveFrom, effectiveTo)` validation | PASS | `effectiveTo > effectiveFrom` enforced on domain, DTO, and DB |
| `5A-41` | Canonical sorted bucket advisory lock protocol | PASS | `TaxRuleService` acquires `tenants FOR SHARE -> pg_advisory_xact_lock(sorted bucket keys) -> tax_rules FOR UPDATE` |
| `5A-42` | Overlapping `ACTIVE` tax rules rejected | PASS | `TaxRule.overlapsInScope` rejects overlapping price-band/effective intervals within `(taxClass, hsn)` with `409 CONFLICT` |
| `5A-43` | Touching non-overlapping time boundaries permitted | PASS | `[T0, T1)` + `[T1, null)` validated disjoint and permitted (`PricingAndGstDomainUnitTests`, `TaxRuleAndPricingIntegrationTest`) |
| `5A-44` | `DRAFT` tax rule mutable prior to activation | PASS | `DRAFT` rules allow updating class, HSN, band, rate, dates, and `DRAFT -> ACTIVE` transition |
| `5A-45` | Already-effective `ACTIVE` rules immutable on core fields | PASS | `TaxRuleService`/`TaxRuleInputPolicy` reject rate/HSN/price-band/`effectiveFrom` edits when `effectiveFrom <= now`, and block reopening/altering already-expired `effectiveTo <= now` (`409 INVALID_TRANSITION`) |
| `5A-46` | Already-effective `ACTIVE` rules allow forward-only `effectiveTo` | PASS | `effectiveTo >= now && effectiveTo > effectiveFrom` allowed to schedule/expire rule cleanly |
| `5A-47` | `ARCHIVED` terminal state transition enforced | PASS | `ACTIVE -> ARCHIVED` & `DRAFT -> ARCHIVED` supported; `ARCHIVED -> ACTIVE` rejected (`409 INVALID_TRANSITION`) |
| `5A-48` | Tax rule creation API implemented | PASS | `POST /api/v1/merchant/tax-rules` returns `201 Created`, `Location`, `ETag`, `Cache-Control: no-store` |
| `5A-49` | Tax rule get-by-ID endpoint & cross-tenant isolation | PASS | `GET /api/v1/merchant/tax-rules/{taxRuleId}` returns `404` across tenants |
| `5A-50` | Tax rule `PATCH` endpoint with `If-Match` `412` guard | PASS | Missing/stale `If-Match` rejected `412 PRECONDITION_FAILED` |
| `5A-51` | Filterable keyset paginated tax rule listing | PASS | `GET /api/v1/merchant/tax-rules` filters `taxClass`, `status`, `hsnCode` with keyset pagination |
| `5A-52` | HMAC keyset cursor tamper & filter/tenant binding | PASS | `CheckoutCursorCodec` rejects modified token, altered filter, or cross-tenant replay (`400`) |
| `5A-53` | Tax rule audit integration & metrics | PASS | `AuditRecorder` logs `TAX_RULE_CREATED`/`UPDATED`/`ARCHIVED`; MeterRegistry tracks mutations & calcs |
| `5A-54` | Merchant tax rule authorization matrix enforced | PASS | `OWNER`/`TAX_MANAGE` allowed; `MANAGER`/`FINANCE`/`CATALOG`/`FULFILMENT`/`SHOPPER`/`PLATFORM`/anon/CSRF-missing denied `401`/`403` |
| `5A-55` | `PricingCalculator` service bean wired & transactional | PASS | `AuthoritativePricingService implements PricingCalculator` |
| `5A-56` | Read-only snapshot pricing execution without side effects | PASS | Uses `executeInTenantRepeatableReadTransaction` (`ISOLATION_REPEATABLE_READ`); `countStockReservations` verified `0` (`TaxRuleAndPricingIntegrationTest`) |
| `5A-57` | Zero client-supplied pricing or tax override fields | PASS | `PricingCommand`/`PricingLineCommand` omit unit price, add-on price, rate bps, and tax overrides |
| `5A-58` | Tenant lifecycle gating by calculation mode | PASS | `CHECKOUT` rejects `RESTRICTED`/`SUSPENDED`/`ARCHIVED`; `PREVIEW` rejects `SUSPENDED`/`ARCHIVED` |
| `5A-59` | Batched catalog configuration resolution (no N+1) | PASS | `CatalogReadFacade.resolveConfigurationsForPricing` batches products, variants, and bound add-ons |
| `5A-60` | Product publish-state eligibility by mode | PASS | `CHECKOUT` & `STOREFRONT_PREVIEW` enforce `PUBLISHED`; `MERCHANT_PREVIEW` allows `DRAFT` |
| `5A-61` | Variant product-ownership & active validation | PASS | `ProductCustomizationService.validateConfigurationsBatch` enforces variant belongs to product and is active |
| `5A-62` | Server `variant.price_paise` authoritative (`compareAt` ignored) | PASS | Verified `129,900` used instead of `199,900` `compareAtPaise` |
| `5A-63` | `TEXT`/`NUMBER`/`OPTION_COMPONENT` add-on validation | PASS | Validates selections cleanly and preserves leading zero strings (`"07"`) |
| `5A-64` | Server add-on price aggregation per line | PASS | Sums `addon_definitions.price_paise` into `addonUnitTotal` & `configuredUnitPrice` |
| `5A-65` | `OPTION_COMPONENT` not double-charged with component SKU | PASS | Verified `129,900 + 3 * 10,000 = 159,900` (50,000 `component_variant` price not double-charged) |
| `5A-66` | Cross-tenant or inactive catalog entities rejected | PASS | Cross-tenant `productId` returns `404`; inactive add-on/variant rejected cleanly |
| `5A-67` | Line count (`<= 100`) and quantity (`1..10_000`) bounds | PASS | Validated in `AuthoritativePricingService` and `PurePricingEngine` |
| `5A-68` | Unique non-blank logical `lineId` enforcement | PASS | Blank or duplicate `lineId` rejected `422 VALIDATION_FAILED` |
| `5A-69` | Origin state resolved via `InventoryReadFacade` | PASS | Reads single active `StockLocationSummary.stateCode()` for `REGULAR`/`COMPOSITION` |
| `5A-70` | Missing active stock location fails closed in registered modes | PASS | Returns `422 TAX_CONFIGURATION_MISSING` for `REGULAR`/`COMPOSITION` |
| `5A-71` | Stock location vs `registeredStateCode` mismatch fails closed | PASS | `PlaceOfSupplyPolicy` rejects state mismatch (`422 TAX_CONFIGURATION_MISSING`) |
| `5A-72` | Delivery address resolved via `CustomerReadFacade` | PASS | `CustomerReadFacade.findOwnedAddressSnapshot(tenantId, customerId, destinationAddressId)` |
| `5A-73` | Unowned or cross-tenant delivery address rejected | PASS | Cross-tenant/other-customer `destinationAddressId` returns `404 NOT_FOUND` |
| `5A-74` | `destinationAddressId` vs `customerId` & `destinationStateCode` checked | PASS | Missing `customerId` or mismatched explicit state rejects `422 VALIDATION_FAILED` |
| `5A-75` | Destination requirement by mode (`CHECKOUT` vs `PREVIEW`) | PASS | `CHECKOUT` requires destination state; `PREVIEW` sets `authoritative=false` & `REGULAR` `taxEstimated=true` when omitted |
| `5A-76` | `UNREGISTERED` zero-tax & destination handling | PASS | Resolves `SupplyType.NOT_APPLICABLE`, `StateTaxComponentType.NONE`, zero tax without requiring GSTIN/stock location |
| `5A-77` | `COMPOSITION` intra-state zero-GST Bill of Supply | PASS | Intra-state returns `COMPOSITION_BILL_OF_SUPPLY`, `0` GST (`TaxRuleAndPricingIntegrationTest`) |
| `5A-78` | `COMPOSITION` inter-state fail-closed guard | PASS | Inter-state rejects `422 UNSUPPORTED_TAX_SCENARIO` (`CGST Act Sec 10(2)(c)`) |
| `5A-79` | `REGULAR` intra-state classification via canonical GST code | PASS | Matches canonical 2-digit GST codes (`"KA"` == `"29"`, `"OR"` == `"21"`) as `INTRA_STATE` |
| `5A-80` | `REGULAR` `SGST` vs `UTGST` component classification | PASS | Selects `UTGST` for `04`/`26`/`31`/`35`/`38` (`Chandigarh` tested) and `SGST` for states/`01`/`07`/`34` |
| `5A-81` | `REGULAR` inter-state `IGST` classification | PASS | Differing GST state codes resolve `INTER_STATE` + `IGST` (`29 -> 27` tested) |
| `5A-82` | `97 OTHER_TERRITORY` supply rejected fail-closed | PASS | Rejected with `422 UNSUPPORTED_TAX_SCENARIO` |
| `5A-83` | Side-effect-free pure `PurePricingEngine` implemented | PASS | Zero repository, network, or clock I/O inside `PurePricingEngine` |
| `5A-84` | Non-INR currency rejected cleanly | PASS | Rejected with `422 VALIDATION_FAILED` (`UNSUPPORTED_CURRENCY`) |
| `5A-85` | Checked overflow protection (`MAX_SAFE_PAISE` = `2^53-1`) | PASS | `PricingMoneyArithmetic` rejects overflow (`Vector Q`: `MAX_SAFE_PAISE * 2` & `Long.MAX_VALUE + 1`) |
| `5A-86` | Negative monetary inputs rejected cleanly | PASS | `requireSafeNonNegative` rejects `< 0` (`422`) |
| `5A-87` | Unit configured price = base + add-ons | PASS | Tested in domain & integration tests |
| `5A-88` | Quantity-aware extended line pricing | PASS | `extendedLineAmount = configuredUnitPrice * quantity` |
| `5A-89` | Effective interval `[effectiveFrom, effectiveTo)` matching | PASS | Inclusive start, exclusive end verified in `Vector S` |
| `5A-90` | Inclusive price band `[min, max]` evaluated on configured unit price | PASS | Verified on exact min/max boundaries & open-ended `max == null` |
| `5A-91` | HSN prefix specificity precedence (`8 > 6 > 4 > NULL`) | PASS | `TaxRuleMatcher` & `Vector T` verify `8 > 6 > 4 > NULL` fallback |
| `5A-92` | Missing active `REGULAR` tax rule fails closed | PASS | Throws `422 TAX_CONFIGURATION_MISSING` (`Vector R` & integration test) |
| `5A-93` | Ambiguous tied rule match fails closed | PASS | Throws `409 CONFLICT` (`TaxRuleMatcher`) |
| `5A-94` | Line discount bounded `0 <= lineDiscount <= extended` | PASS | Excess line discount rejected `422` (`Vector P`) |
| `5A-95` | `BigInteger` largest-remainder order discount allocation | PASS | Zero float error; exact proportional floor + remainder distribution (`Vectors K/L/M`) |
| `5A-96` | Order-independent `lineId ASC` remainder tie-breaking | PASS | Shuffled input lists produce identical line & order totals (`Vector M` & 1,000-case property test) |
| `5A-97` | Ineligible lines excluded from order discount allocation | PASS | Lines with `eligibleForOrderDiscount = false` receive `0` allocated order discount |
| `5A-98` | Excess order discount > eligible subtotal rejected | PASS | Rejected `422 DISCOUNT_EXCEEDS_ELIGIBLE_AMOUNT` |
| `5A-99` | Allocated line order discounts sum exactly to order discount | PASS | Asserted in Golden Vectors & all 1,000 property iterations |
| `5A-100` | Zero-value & 100%-discounted lines compute zero tax/payable | PASS | `Vector N` & `Vector O` verified |
| `5A-101` | Tax-inclusive extraction (`BigDecimal HALF_UP`) | PASS | `taxable = round_HALF_UP(net * 10000 / (10000 + bps))`, `tax = net - taxable` (`Vectors A–C, G–L`) |
| `5A-102` | Tax-exclusive addition (`BigDecimal HALF_UP`) | PASS | `tax = round_HALF_UP(net * bps / 10000)`, `payable = net + tax` (`Vectors D–F`) |
| `5A-103` | Intra-state even & odd-paise `CGST`/`SGST` (`UTGST`) split | PASS | `cgst = round_HALF_UP(totalTax / 2)`, `state = totalTax - cgst` (odd paise `Vector C`/`F` tested) |
| `5A-104` | Inter-state `IGST` equals line `totalTax` (`CGST=SGST=UTGST=0`) | PASS | Verified in `Vector B`, `Vector E`, and integration tests |
| `5A-105` | Aggregate GST totals equal exact sum of line GST breakdowns | PASS | Asserted inside `PurePricingEngine.verifyAggregateReconciliation` & all tests |
| `5A-106` | Exact-paise invariant `totalTaxable + totalGst == finalPayable` | PASS | Asserted in engine postcondition check & 1,000 property cases |
| `5A-107` | Tax-inclusive reconciliation `payable == subtotal - discount` | PASS | Verified across discounted & non-discounted inclusive vectors |
| `5A-108` | Mixed tax slabs & mixed HSNs in single calculation | PASS | `Vector U` & multi-line vectors verified |
| `5A-109` | Distinct `REGULAR_EXEMPT` vs `REGULAR_ZERO_RATED` treatments | PASS | Distinct `TaxTreatment` enums with zero tax verified |
| `5A-110` | `UNREGISTERED` selling price preserved untouched | PASS | `Vector I` & integration test verify no tax deduction from selling price |
| `5A-111` | `MERCHANT_PREVIEW` & `STOREFRONT_PREVIEW` non-authoritative | PASS | Strictly returns `authoritative = false` regardless of GST mode (`TaxRuleAndPricingIntegrationTest`) |
| `5A-112` | `CHECKOUT` calculation returns `authoritative = true` | PASS | Strictly returns `authoritative = true` |
| `5A-113` | Deep immutability of pricing output graph | PASS | All result/line/addon/breakdown/rule records & unmodifiable `List.copyOf` lists |
| `5A-114` | Reusable `calculateAncillaryChargeTax` helper ready for Phase 5D | PASS | `Vector V` verifies shipping charge GST reuse |
| `5A-115` | Golden Vectors `A`–`V` implemented & passing | PASS | `PricingAndGstDomainUnitTests` (`6/6` methods pass, including explicit Vectors `T`/`U`/`V` + `MAX_SAFE_PAISE`/JSON round-trip) |
| `5A-116` | 1,000-case deterministic & permutation property suite passed | PASS | `deterministicSeededPropertyInvariantsAcross1000Cases` passes `1,000/1,000` cases |
| `5A-117` | Concurrency Scenario 1: duplicate active rule race | PASS | `TaxConfigurationConcurrencyIntegrationTest`: 4 threads -> 1 succeeds, 3 `409 CONFLICT` |
| `5A-118` | Concurrency Scenario 2: overlapping band creation race | PASS | `TaxConfigurationConcurrencyIntegrationTest`: 4 threads -> 1 succeeds, 3 `409 CONFLICT` |
| `5A-119` | Concurrency Scenario 3: concurrent `DRAFT` optimistic `PATCH` race | PASS | `TaxConfigurationConcurrencyIntegrationTest`: 4 threads -> 1 succeeds, 3 `412 PRECONDITION_FAILED` |
| `5A-120` | Concurrency Scenario 4: pricing reads vs concurrent rule creation | PASS | `TaxConfigurationConcurrencyIntegrationTest` passes cleanly |
| `5A-121` | Concurrency Scenario 5: pricing reads vs GST registration toggle & snapshot isolation | PASS | `TaxConfigurationConcurrencyIntegrationTest` verified under deterministic `REPEATABLE READ` barrier race |
| `5A-122` | Concurrency Scenario 6: dual-tenant concurrent identical rules | PASS | `TaxConfigurationConcurrencyIntegrationTest`: both Kitroom & Loomcraft succeed cleanly |
| `5A-123` | Concurrency Scenario 7: rule mutation vs tenant lifecycle transition | PASS | `TaxConfigurationConcurrencyIntegrationTest`: zero deadlocks |
| `5A-124` | Concurrency Scenario 8: outer TX rollback leaves zero artifacts | PASS | Rule & audit counts unchanged (`TaxConfigurationConcurrencyIntegrationTest` & `TaxRuleAndPricingIntegrationTest`) |
| `5A-125` | 5/5 consecutive concurrency stress runs passed | PASS | Verified `5/5` consecutive `TaxConfigurationConcurrencyIntegrationTest` runs (`4/4` tests per run, `0` failures/`0` deadlocks) |
| `5A-126` | End-to-end pricing, add-ons, GST modes & HTTP RBAC suite passed | PASS | `TaxRuleAndPricingIntegrationTest`: `7/7` tests passed |
| `5A-127` | Stale calendar-drift coupling across integration harnesses remediated | PASS | Updated all 19 `TenantIsolationSuite`/auth harnesses to `IsolationTestSupport.currentTestSecond()`/`suite.clock()` relative advances |
| `5A-128` | PostgreSQL roles & Flyway migration suite passed | PASS | `PostgresRolesAndFlywayIntegrationTest`: `7/7` tests passed (`32` migrations) |
| `5A-129` | PostgreSQL `FORCE RLS` & context isolation suite passed | PASS | `PostgresRlsAndContextIsolationIntegrationTest`: `39/39` tests passed across `36` tables |
| `5A-130` | Multi-version migration upgrade integration suite passed | PASS | `CatalogMigrationUpgradeIntegrationTest`: `1/1` passed (`V031 -> V032`) |
| `5A-131` | Spring Modulith & ArchUnit verification passed | PASS | `ModuleArchitectureTests`: `2/2` passed |
| `5A-132` | RBAC permission matrix & shared money unit tests passed | PASS | `RbacPermissionMatrixUnitTests` (`102/102`) & `MoneyAndClockTests` (`4/4`) passed |
| `5A-133` | Full backend `clean verify` regression passed | PASS | `370/370` tests across `53` suites (`0` failures, `0` errors, `0` skipped) |
| `5A-134` | Spotless & Checkstyle gates passed | PASS | `428` Java + `7` format Spotless files clean; `0` Checkstyle violations |
| `5A-135` | CycloneDX SBOM artifact generated | PASS | `apps/backend/target/bom.json` generated (`181` components) |
| `5A-136` | OpenAPI spec & `@commerceos/api-client` synchronized | PASS | `pnpm openapi:generate`, `OpenApiContractSyncTest`, `pnpm openapi:check` passed with zero drift |
| `5A-137` | Frontend & workspace gates passed sequentially | PASS | `pnpm format:check`, `peers check`, `typecheck`, `lint`, `test` (`19/19`, 6 suites), `build`, `audit --audit-level=high` (`0` vulns) |
| `5A-138` | Persistent Compose DB backed up & upgraded `V031 -> V032` | PASS | Backup (`239,589` bytes in `%TEMP%`); `tenants=2, products=2, tenant_settings=2, MIN_VERSION=1, NULL_VERSION=0, TAX_RULES_COUNT=0` |
| `5A-139` | Idempotent restart against upgraded persistent DB verified | PASS | `RUN_2` logged 0 pending migrations & returned `/actuator/health` HTTP `200 UP` |
| `5A-140` | SQL LF & executable wrapper hygiene verified | PASS | `CRLF_SQL_SH_COUNT=0`, `apps/backend/mvnw` `100755`, `git diff --check` clean |
| `5A-141` | Pre-pilot legal/CA statutory items (`R-05`) recorded | PASS | Section 2 above explicitly separates statutory interpretations from technical controls |
| `5A-142` | Future coupon (`5B`) contract compatibility verified | PASS | `PricingDiscountInput` accepted without implementing coupons/counters/redemptions |
| `5A-143` | Future cart/quote/order/invoice/refund (`5C`–`7C`) compatibility verified | PASS | Line `TaxRuleSnapshot`, `TaxBreakdown`, `AncillaryChargeTaxResult` ready without premature tables |
| `5A-144` | Project & architecture documentation reconciled | PASS | Updated `CURRENT_STATE.md`, `DATABASE_DESIGN.md`, `SYSTEM_ARCHITECTURE.md`, `SECURITY_ARCHITECTURE.md`, `DEVELOPMENT_ROADMAP.md`, `PHASE_5A_SIGNOFF.md` |
| `5A-145` | Operational & local tool limitations reported honestly | PASS | Stopped `clamav` (`3.5 GiB` VM) & missing local `gitleaks`/`actionlint`/`trivy` reported without false claims |
| `5A-146` | Selective Git staging & authorized direct `main` checkpoint prepared | PASS | Reviewed working tree staged selectively atop `ba5497f` on `main` (`protected: false`); pushed and monitored for 5/5 remote CI closure |
