# CommerceOS — Milestone II Phase 3 Sign-Off (Catalog Engine & Storefront Foundation)

**Status:** **PHASE 3 LOCALLY VERIFIED & SECURITY-REVIEWED — PENDING FINAL PHASE 3D COMMIT/PUSH TO `main` AND ALL 5 REMOTE CI GATES**
**Base Checkpoint:** `bed693c895e12f2b6a8301924bf924789b76987b` (`main`, Phase 3C CI Run `46691817893` passed `5/5`)
**Date:** `2026-12-01`

---

## 1. Phase 3 Subphase Summary

| Subphase | Scope | Key Controls & Artifacts | Checkpoint Status |
|---|---|---|---|
| `3A` | Domain-Neutral Product Catalog & Size Guides | `V012`–`V013`, `products`, `size_guides` (`CM`/`IN` `2.54` conversion, whole-section overrides), tenant-scoped slug uniqueness, lifecycle (`DRAFT`/`PUBLISHED`/`ARCHIVED`), provisional HSN (`R-05` pending CA review), `If-Match` `412`, HMAC keyset cursors, `CatalogIsolationIntegrationTest` | Pushed (`fefd424`), CI Run `46603315582` `5/5` |
| `3B` | Product Variants, SKUs & Secure Media Pipeline | `V014`–`V016`, domain-neutral variant `attributes`, deterministic SHA-256 `option_signature`, integer-paise `Money.inr`, `weight_g` & dimensions, S3 SigV4 quarantine `POST`, real ClamAV `1.5.5` `zINSTREAM\0`, TwelveMonkeys EXIF stripping & derivative generation, `RealProductPublicationReadiness` | Pushed (`d3aa3b1`), CI Run `46632772135` `5/5` |
| `3C` | Categories, Collections, Search & Storefront Seed | `V017`–`V021`, `pg_trgm 1.6`, weighted `'simple'` FTS `search_vector`, `tenants FOR UPDATE` acyclic category trees (`<= 10` depth), ordered `DEFERRABLE` collections, variant-accurate filters, `/api/v1/storefront/**` public GET endpoints, `RedisPublicRateLimiter` `FAIL_CLOSED` `prod`, `themes`/`pages`/`page_sections` | Pushed (`bed693c`), CI Run `46691817893` `5/5` |
| `3D` | Generic Add-Ons, Customization Validation & Component Links | `V022`–`V023`, `addon_definitions` (`TEXT`/`NUMBER`/`OPTION_COMPONENT`), `product_addons`, NFC normalization + JDK 21 `BreakIterator` graphemes (`1..20`) + BiDi/control/`Cf`/surrogate blocking, strict `^[0-9]{1,2}$` strings, constraint intersection, reverse-dependency deactivation/archival locks, `ProductCustomizationService`, `PublicProductDetail.addons`, text-free audit logs | **Targeted Security Review Complete — Locally Verified Uncommitted (`main`)** |

---

## 2. Database & Isolation Baseline (`V001`–`V023`)

- **Flyway Schema History:** `23` applied migrations (`V001`–`V023`, schema version `023`, `validate-on-migrate: true`). Local persistent Compose PostgreSQL synchronized `V021 -> V023` cleanly with external backup `commerceos-v021-backup.sql` in `%TEMP%` outside the repository.
- **PostgreSQL `FORCE ROW LEVEL SECURITY`:** Verified dynamically across all **`26`** tenant-scoped tables in `public` (`PostgresRlsAndContextIsolationIntegrationTest`), including `addon_definitions` (`SELECT, INSERT, UPDATE` only for `app_runtime`, zero `DELETE`) and `product_addons` (`SELECT, INSERT, UPDATE, DELETE` strictly for atomic product binding replacement).
- **`app_runtime` Privilege Model:** Non-`BYPASSRLS` role operating under transaction-local `app.tenant_id` (`TenantTransactionExecutor`, fail-closed) with `3` restricted `SECURITY DEFINER` pre-tenant lookup functions owned by `NOLOGIN rls_lookup_owner`.

---

## 3. Targeted Phase 3D Security Review Findings & Corrections

1. **Definition Schema Narrowing vs Existing Bindings (`AddonInputPolicy`, `AddonService`, `AddonJdbcRepository`):**
   - `AddonInputPolicy.resolveEffectiveTextSchema` and `resolveEffectiveNumberSchema` updated to compute strict policy intersections across `characterClass`, `maxGraphemes`, and `minDigits`/`maxDigits` instead of letting an existing product override widen past a tightened definition.
   - `AddonService.updateAddon` rejects incompatible `NUMBER` schema updates whose digit range produces an empty intersection with bound product overrides (`409 INVALID_TRANSITION`).
2. **Reverse-Dependency Component Lifecycle & Self-Component Guards (`VariantService`, `ProductService`, `AddonService`, `AddonJdbcRepository`):**
   - `VariantService.updateVariant` blocks deactivating a component variant (`409 INVALID_TRANSITION`) while referenced by a required add-on on any `PUBLISHED` product.
   - `ProductService.archiveProduct` blocks archiving a component product (`409 INVALID_TRANSITION`) while any of its variants is referenced by a required add-on on a `PUBLISHED` product.
   - `AddonService.updateAddon` blocks updating `componentVariantId` to a variant belonging to a product already bound to that add-on (`422 SELF_COMPONENT_BINDING`).
   - All catalog mutations execute inside `tenants FOR UPDATE` serialization before acquiring entity locks, eliminating write-skew races between publication and component deactivation/archival.
3. **Backend/Frontend Unicode Parity (`packages/validation`):**
   - Extended `hasProhibitedAddonTextChars` to reject all Unicode `Cf` format chars and all non-ASCII Unicode `Zs` space separators prior to `trim()`, matching `AddonTextSanitizer`, and aligned optional `uppercaseFold` to fold ASCII `'a'..'z'` deterministically. Frontend validation remains advisory UX guidance; backend Java validation is authoritative.

---

## 4. Downstream Phase `4A–10E` Integration Contracts

Catalog Phase 3 intentionally stops cleanly before inventory allocation, pricing quotes, and ordering:

- **Phase 4A (Inventory Items, Balances & Ledger):** Provision inventory records per `product_variants` SKU (including SKUs used as `OPTION_COMPONENT` targets).
- **Phase 4B (Atomic Stock Reservations):** Consume `CatalogReadFacade.validateProductConfiguration`, map `baseVariant` (`qty`) plus aggregated `ComponentRequirement` entries (`qty * component.quantity`) to inventory items, and acquire sorted `FOR UPDATE` stock locks atomically.
- **Phase 5A / 5C (Pricing, GST & Cart Merge):** Re-validate customization selections server-side via `ProductCustomizationService`, compute tax/GST splits cleanly (`R-05` CA confirmation), and merge cart items using `variantId` + `configurationHash` without allowing stale cart prices to become authoritative.
- **Phase 6A (Order Snapshots & Post-Order Immutability):** Persist immutable `order_item_addons` snapshots (code, label, normalized value, unit price delta, component variant ID/SKU, `configurationHash`) rather than referencing mutable catalog definitions by foreign key alone, and enforce post-order SKU immutability policies as specified in Phase 6.
- **Phase 7 (Fulfilment & Returns):** Propagate sanitized customization values, component SKUs, and `configurationHash` safely with strict output escaping across packing slips and return workflows.
- **Phase 8D & 9B (Storefront & Merchant UI):** Build storefront customization widgets and merchant add-on administration screens over regenerated `@commerceos/api-client` and `@commerceos/validation` contracts.
- **Phase 10E (Commercial Entitlement Accounting):** Wire live subscription plan counters (`feature_addons_enabled`, `max_products`, `max_skus`, `max_storage_mb`) replacing `FailClosedEntitlementChecker` in commercial production deployments.

> **Production Readiness Notice:** CommerceOS is **NOT** production-ready yet; Phases `4A–11E` and external reviews (`R-02`–`R-07`) remain pending per `.ai/CURRENT_STATE.md`. Full Phase 3 formal closure requires direct commit/push of Phase 3D to `main` and `5/5` remote GitHub Actions CI verification.
