# Generic Add-Ons, Unicode Customization Validation & Component Links (Phase 3D)

This document captures the domain-neutral customization architecture implemented in **Phase 3D (`BR-CAT-03`)** within `com.commerceos.catalog` and projected onto anonymous public product detail views in `com.commerceos.storefront`.

## 1. Domain-Neutral Data Model & Migrations (`V022`–`V023`)

CommerceOS defines reusable tenant-scoped add-ons in two normalized PostgreSQL tables without industry-specific hardcoding or arbitrary expression evaluation:

- **`public.addon_definitions` (`V022__catalog_addon_definitions.sql`):**
  - `id`, `tenant_id` (`REFERENCES tenants(id)`), lowercase normalized `code` (`uk_addon_definitions_tenant_code`), `type` (`TEXT | NUMBER | OPTION_COMPONENT`), `label`, integer-paise `price_paise >= 0`, `currency = 'INR'`, bounded structured `validation_schema jsonb`, optional `component_variant_id`, `active`, `version >= 1`, timestamps.
  - **Relational Integrity & Type Coupling:**
    - `uk_addon_definitions_tenant_id_type UNIQUE (tenant_id, id, type)` enables composite foreign-key coupling from `product_addons`.
    - `chk_addon_definitions_type_component CHECK` enforces `component_variant_id IS NOT NULL` strictly for `OPTION_COMPONENT` and `NULL` for `TEXT`/`NUMBER`.
    - `fk_addon_definitions_tenant_component FOREIGN KEY (tenant_id, component_variant_id) REFERENCES public.product_variants(tenant_id, id)` blocks cross-tenant component variant references at the database layer.
  - **Least Privilege & RLS:** `ENABLE ROW LEVEL SECURITY`, `FORCE ROW LEVEL SECURITY`, tenant isolation policy (`current_setting('app.tenant_id', true)`), and `app_runtime` privileges restricted strictly to `SELECT, INSERT, UPDATE` (zero `DELETE` grant).
- **`public.product_addons` (`V023__catalog_product_addons.sql`):**
  - `id`, `tenant_id`, `product_id`, `addon_id`, `addon_type`, integer `position >= 0`, `constraints jsonb`, timestamps.
  - **Composite FKs:** `(tenant_id, product_id) -> products(tenant_id, id)` and `(tenant_id, addon_id, addon_type) -> addon_definitions(tenant_id, id, type)` guarantee same-tenant bindings and lock `addon_type` to the definition type.
  - **Uniqueness & Privileges:** `uk_product_addons_pair UNIQUE (tenant_id, product_id, addon_id)`. `FORCE ROW LEVEL SECURITY` enabled; `app_runtime` holds `SELECT, INSERT, UPDATE, DELETE` strictly on `product_addons` for atomic ordered binding replacement (`PUT /api/v1/merchant/products/{productId}/addons`).
- Together with Milestone I and Phases 3A–3C, **all `26` tenant-scoped tables** in `public` enforce `FORCE ROW LEVEL SECURITY` (`PostgresRlsAndContextIsolationIntegrationTest`).

## 2. Add-On Types, Validation Schemas & Narrowing Constraints

`AddonValidationSchema` is a closed Java sealed hierarchy matching `AddonType`:

1. **`TEXT` (`TextAddonSchema`):**
   - Fields: `minGraphemes` (`1..maxGraphemes`, default `1`), `maxGraphemes` (`1..20`, default `20`), `characterClass` (`TextCharacterClass`), `uppercaseFold` (`boolean`, default `false`).
   - Closed character-class policies (`TextCharacterClass`, ordered monotonically by permissiveness rank):
     - `PRINT_LATIN_UPPER_DIGITS` (rank `0`): ASCII `A–Z`, `0–9`, `' '`, `'-'`, `'.'`.
     - `LATIN_ALPHANUMERIC_BASIC` (rank `1`): `A–Z`, `a–z`, `0–9`, `' '`, `'-'`, `'.'`, `'''`.
     - `UNICODE_LETTERS_MARKS_DIGITS_BASIC` (rank `2`): `Character.isLetter(cp)`, `NON_SPACING_MARK`, `COMBINING_SPACING_MARK`, `0–9`, `' '`, `'-'`, `'.'`.
2. **`NUMBER` (`NumberAddonSchema`):**
   - Fields: `minDigits` (`1..2`, default `1`), `maxDigits` (`minDigits..2`, default `2`).
3. **`OPTION_COMPONENT` (`ComponentAddonSchema`):**
   - Links to a tenant-owned physical `product_variants` row (`componentVariantId`) representing a bundled physical SKU (e.g., an accessory, patch, card, or hardware add-on).

### Product Constraint Narrowing Rules & Definition Updates

`ProductAddonBinding` stores optional `ProductAddonConstraints` (`required`, `maxGraphemesOverride`, `characterClassOverride`, `minDigitsOverride`, `maxDigitsOverride`). Validation forbids constraint widening or cross-type overrides:

- **Effective `TEXT` bounds (Intersection):** `AddonInputPolicy.resolveEffectiveTextSchema` computes `effectiveMax = min(base.maxGraphemes, maxGraphemesOverride)` (`effectiveMin = min(base.minGraphemes, effectiveMax)`), and selects the stricter `TextCharacterClass` (`characterClassOverride.isAtMostAsPermissiveAs(base.characterClass)` ? override : base). Tightening a `TEXT` definition from `20` to `10` graphemes or narrowing its class never silently widens an existing `15`-grapheme or broader product override.
- **Effective `NUMBER` bounds & Update Guard:** `AddonService.updateAddon` rejects (`409 INVALID_TRANSITION`) any `NUMBER` schema update whose `[minDigits, maxDigits]` interval would have an empty intersection with any bound product's `minDigitsOverride` / `maxDigitsOverride`, while `AddonInputPolicy.resolveEffectiveNumberSchema` clamps bounds safely so `minDigits <= maxDigits` always holds.
- **`OPTION_COMPONENT`:** Accepts only `required` (`boolean`); any text/number overrides fail with `INCOMPATIBLE_CONSTRAINT`.

## 3. Unicode Security, BiDi Defense & Grapheme Counting

`AddonTextSanitizer` and browser/Node helper `@commerceos/validation` (`normalizeAddonPrintText`, `hasProhibitedAddonTextChars`, `countGraphemes`) enforce consistent Unicode security rules:

- **Pre-normalization raw bound:** Inputs exceeding `MAX_RAW_TEXT_UTF16_UNITS = 160` UTF-16 code units are rejected immediately (`RAW_INPUT_TOO_LARGE`) to prevent combining-mark denial of service before normalization.
- **NFC only (never NFKC):** Trims leading/trailing whitespace via `trim()`, checks for unpaired UTF-16 surrogates and prohibited code points **both pre- and post-normalization**, and normalizes using `Normalizer.Form.NFC` (`UTF-8` NFC preserves linguistic script equivalence without silent NFKC compatibility folding).
- **Prohibited code points (`INVALID_CHARACTERS`):**
  - C0 controls (`U+0000–U+001F`) and DEL/C1 controls (`U+007F–U+009F`).
  - BiDi controls (`U+202A–U+202E`, `U+2066–U+2069`, `U+200E`, `U+200F`, `U+061C`).
  - All Unicode `Format` (`Character.FORMAT`, general category `Cf`) characters (including zero-width joiners/non-joiners/BOM unless explicitly permitted — blocked uniformly here).
  - Unpaired UTF-16 surrogates and non-ASCII space separators (`Character.SPACE_SEPARATOR` where `cp != ' '`).
- **Optional uppercase folding:** `uppercaseFold` defaults to `false`; when `true` with `PRINT_LATIN_UPPER_DIGITS`, folds ASCII `'a'..'z'` to `'A'..'Z'` deterministically without locale-dependent Turkish/Lithuanian casing surprises.
- **Grapheme counting & frontend/backend parity:** Uses JDK 21 `BreakIterator.getCharacterInstance(Locale.ROOT)` (and `Intl.Segmenter(undefined, { granularity: 'grapheme' })` in `@commerceos/validation`), measuring human-perceived extended grapheme clusters rather than `.length()` UTF-16 code units. The frontend helper (`hasProhibitedAddonTextChars` using `\p{Cf}`, `\p{Zs} != ' '`, `\p{Cc}` and unpaired surrogate detection plus ASCII `foldAsciiLowercase`) mirrors the Java rules for advisory client feedback, while backend Java `AddonTextSanitizer` remains authoritative.
- **Strict `NUMBER` string preservation:** `StrictJsonStringDeserializer` rejects non-string JSON scalars (`7`, `true`) on `AddonSelectionInput.inputValue`, and `AddonInputPolicy.validateNumberString` enforces `^[0-9]{1,2}$` plus `[minDigits, maxDigits]`, preserving exact leading-zero strings (`"00"`, `"07"`, `"10"`) and rejecting whitespace or decimals.

## 4. Physical Component References, Self-Link Prevention & Inventory Boundary

- When binding or updating an `OPTION_COMPONENT` add-on via `AddonService`, canonical locking acquires `tenants FOR UPDATE -> addon FOR UPDATE -> component_variants FOR SHARE` (or `tenants FOR UPDATE -> product FOR UPDATE -> addons/component_variants FOR SHARE` for product bindings).
- Component variants must belong to the same tenant, be `active = true`, `currency = 'INR'`, `weightG > 0`, `pricePaise >= 0`, and belong to a non-`ARCHIVED` parent product (`COMPONENT_VARIANT_INACTIVE`).
- An add-on referenced by a product cannot bind to a variant of that same product (`SELF_COMPONENT_FORBIDDEN`), switching `componentVariantId` on an already-bound add-on to a variant of any bound product fails (`SELF_COMPONENT_BINDING`), and a variant of product `P` bound via add-on `A` cannot attach `A` back to `P` (acyclic/non-recursive single-hop component linkage).
- **Reverse-dependency guards on `PUBLISHED` products:** `VariantService.updateVariant` blocks deactivating a component variant (`409 INVALID_TRANSITION`), `ProductService.archiveProduct` blocks archiving a component's parent product (`409 INVALID_TRANSITION`), and `AddonService.updateAddon` blocks deactivating an add-on (`409 INVALID_TRANSITION`) whenever any `PUBLISHED` product binds that add-on with `required = true`. All catalog mutations acquire `tenants FOR UPDATE` before locking entities, preventing publication vs component deactivation write-skew.
- Inventory stock checks, warehouse reservations, and stock deduction are **explicitly excluded from Phase 3D** and belong to **Phase 4A–7E**.

## 5. Server-Calculated Pricing, Deterministic Hash & Public Projection

`ProductCustomizationService.validateConfiguration(ValidateProductConfigurationCommand)` and `CatalogReadFacade.validateProductConfiguration` validate client selections transactionally (`executeInTenantReadOnlyTransaction`):

- Requires active non-`ARCHIVED` product (and `PUBLISHED` when `requirePublishedProduct = true`), active eligible base variant (`currency = 'INR'`, `weightG > 0`), distinct bound active add-ons (`max 20` per product), all `required` bindings selected, and for `OPTION_COMPONENT` either `"SELECTED"` or exact matching `componentVariantId`.
- Computes server-side `addonTotalDelta` and `configuredUnitPrice` from DB catalog prices using `Money.inr` and `Math.addExact` guarded by `VariantInputPolicy.MAX_SAFE_JS_PAISE` (`9,007,199,254,740,991L`).
- Aggregates sorted `ComponentRequirement(componentVariantId, sku, quantity)`.
- Computes canonical SHA-256 `configurationHash` over selections sorted by `addonId` using length-prefixed framing (`v1|<count>|<len>:<addonId>|<len>:<type>|<len>:<normalizedValue>|<len>:<componentVariantId>|`), excluding mutable display labels and live prices so identical technical selections hash identically across label/price edits.
- **Storefront Projection (`PublicProductDetail.addons`):** `PublicCatalogService` fetches bound add-ons for published products via a single tenant-scoped join query, filtering out inactive add-on definitions and `OPTION_COMPONENT` links whose target variant or component product is inactive or archived. Future **Phase 4B/5A** checkout validation remains authoritative for `required` runtime availability (`REQUIRED_ADDON_UNAVAILABLE`).

## 6. API Surface, Entitlements & Privacy Controls

- **Merchant Endpoints (`hasRole("MERCHANT")`, `CatalogSecurityConfigurer`, `X-Tenant-Id` required, `If-Match` on mutations):**
  - `GET /api/v1/merchant/addons` (`listAddons`, cursor-paginated with HMAC scope `ADDONS`, optional `type` and `active` filters)
  - `POST /api/v1/merchant/addons` (`createAddon`; checks `CatalogEntitlementPolicy.checkAddonCreationAllowed` -> active tenant + `feature_addons_enabled` via `EntitlementChecker`, failing closed in `prod` without an active entitlement provider)
  - `GET /api/v1/merchant/addons/{addonId}` (`getAddon` + `ETag`)
  - `PATCH /api/v1/merchant/addons/{addonId}` (`updateAddon` + required `If-Match`; `code` & `type` immutable; blocks deactivating add-ons required by `PUBLISHED` products with `409 INVALID_TRANSITION`)
  - `GET /api/v1/merchant/products/{productId}/addons` (`getProductAddons` + product `ETag`)
  - `PUT /api/v1/merchant/products/{productId}/addons` (`replaceProductAddons` + required product `If-Match`; enforces active/component/self-link checks for `PUBLISHED` products; `ProductService.publishProduct` re-validates required add-on & component readiness)
- **Public Storefront Endpoint:** `GET /api/v1/storefront/products/{slug}` includes `addons: PublicProductAddon[]` with effective resolved constraints (`minGraphemes`, `maxGraphemes`, `characterClass`, `uppercaseFold`, `minDigits`, `maxDigits`, `required`) and `componentVariantId` / `componentSku`.
- **Audit & Log Privacy:** Add-on definitions and bindings emit append-only `TenantAuditEntry` records containing identifiers (`addonId`, `code`, `type`, `productId`, counts) only. `ProductCustomizationService` logs zero shopper customization text/numeric values and zero PII (`AddonTextSanitizer` text stays out of application logs and audit tables).

## 7. Downstream Integration Boundaries (Phases `4B–9B`)

- **Phase 4B / 5A / 6A / 6B (Cart, Pricing & Orders):** Call `CatalogReadFacade.validateProductConfiguration` server-side before cart persistence, price calculation, and order placement; aggregate `baseVariant` (`qty`) plus `ComponentRequirement` quantities (`qty * component.quantity`) into Phase 4A/4B canonical sorted stock locks, and persist immutable snapshots (`order_item_addons`: code, label, normalized value, unit price delta, component variant SKU/ID, `configurationHash`) rather than referencing live mutable add-on rows.
- **Phase 5C (Tax Engine):** Treat add-on charges cleanly alongside parent item GST rules (subject to India CA `R-05` review).
- **Phase 7 (Fulfilment & Production Slips):** Emit normalized validated values, `ComponentRequirement` pick-list SKUs, and `configurationHash` safely into merchant packing/production workflows with explicit output escaping.
- **Phase 8D (Storefront Customization UI) & Phase 9B (Merchant Catalog & Add-On UI):** Consume regenerated `@commerceos/api-client` types (`PublicProductAddon`, `AddonDefinitionResponse`, `ProductAddonBindingResponse`) and `@commerceos/validation` (`addonNumberStringSchema`, `normalizeAddonPrintText`, `hasProhibitedAddonTextChars`, `countGraphemes`).
