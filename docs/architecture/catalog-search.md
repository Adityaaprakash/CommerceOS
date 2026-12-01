# CommerceOS — Domain-Neutral Catalog Search, Taxonomy & Storefront Seed Architecture

Architecture and security specification for Phase 3C (`V017`–`V021`) across `catalog`, `storefront`, `tenancy`, and `shared`.

## 1. Domain-Neutral Catalog Taxonomy & Attribute Rules

- **Descriptive vs. Variant Axes (`V014`, `V017`):**
  - `attributes.is_variant_axis = true` binds strictly to `variant_attribute_values` (`V015`).
  - `attributes.is_variant_axis = false` binds strictly to `product_attribute_values` (`V017`) via composite foreign key `(tenant_id, attribute_id, is_variant_axis)` -> `attributes(tenant_id, id, variant_axis)`.
  - Cardinality rules enforced in `ProductTaxonomyService`: `SELECT` permits multiple distinct values per attribute per product, while `TEXT`, `NUMBER`, and `BOOLEAN` allow at most one value per attribute per product.
  - Axis mode switches (`variantAxis`) via `PATCH /api/v1/merchant/attributes/{attributeId}` fail closed (`409 INVALID_TRANSITION`) whenever existing SKU variants or products already reference that attribute.
- **Acyclic Categories (`V018`):**
  - `categories` supports hierarchical trees (`parent_id` composite FK `(tenant_id, parent_id)` -> `(tenant_id, id)`, `chk_categories_no_self_parent`) bounded to `MAX_TREE_DEPTH = 10` levels.
  - Opposing parent moves (`A -> B` vs `B -> A`) are serialized inside the transaction by locking the tenant row (`tenants FOR UPDATE` via `MerchantAuthorizationGuard`) before executing recursive CTE cycle/depth inspection (`CategoryJdbcRepository`).
  - Ancestor deactivation (`active = false`) computes `effectiveActive = false` recursively for descendants and excludes their subtree from public category filtering without destroying child configuration.
- **Curated Ordered Collections (`V019`):**
  - `collections` (`DRAFT | PUBLISHED | ARCHIVED`, `revision >= 1`) stores manual product ordering in `collection_products` using `UNIQUE (tenant_id, collection_id, position) DEFERRABLE INITIALLY DEFERRED`, enabling atomic reorder swaps inside a single transaction.
  - Public collection detail excludes non-`PUBLISHED`, variantless, or media-less products without mutating stored collection assignments.

## 2. PostgreSQL Search, Trigram Autocomplete & Filtering (`V020`)

- **Weighted `search_vector` (`tsvector`):**
  - Indexed via GIN (`idx_products_search_vector`) using the `'simple'` dictionary config (`A` = `products.title` + active `product_variants.sku`; `B` = assigned `categories.title` + descriptive `product_attribute_values` labels; `C` = `products.description`).
  - Refreshed synchronously on product, variant, attribute, category, and assignment mutations under tenant `FORCE RLS`.
  - Initial backfill in `V020` binds `app.tenant_id` transaction-locally per tenant via `PERFORM set_config('app.tenant_id', ..., true)` under `FORCE ROW LEVEL SECURITY`.
- **`pg_trgm` Prefix & Typo Autocomplete (`GET /api/v1/storefront/search/suggestions`):**
  - Backed by `pg_trgm` installed in `public` by `migration_owner` with partial GIN trigram indexes (`idx_products_title_trgm` on `lower(title) WHERE status = 'PUBLISHED'`, `idx_product_variants_sku_trgm` on `lower(sku) WHERE active = true`). `01-init-roles.sh` grants `CREATE ON DATABASE` to `migration_owner` (`app_runtime` never receives DDL privileges) so extension installation requires no `SUPERUSER`; in hardened production environments with isolated migration jobs, ops may grant this privilege only for extension migrations or revoke it after `V020`.
  - Prefix queries (`LIKE ... ESCAPE '\'`), `%`, and word-similarity (`<%` with bounded transaction-local threshold `0.35`) return deduplicated published products that have eligible active variants and published sanitized media.
  - Rate-limited per `(tenantId, clientIpHash)` via Redis Lua fixed-window (`RedisPublicRateLimiter`):
    - Only trusts `X-Forwarded-For` when `trustForwardedHost=true` and `remoteAddr` matches `trustedProxyCidrs`, peeling trusted proxy hops **right-to-left** across all header lines and falling back safely to `remoteAddr` on any blank/malformed hop or all-proxy chain. Production edge ingress MUST strip/overwrite incoming client `X-Forwarded-For` headers and append the true socket peer address.
    - Base `application.yml` and `StorefrontProperties` default `redis-outage-policy` to `FAIL_CLOSED` (`503`), and `StorefrontStartupValidator` rejects non-`FAIL_CLOSED` outage policies whenever the `prod` profile is active (`LOCAL_FALLBACK` is opt-in in `application-local.yml`).
- **Variant-Accurate Filtering, Pricing & Keyset Pagination:**
  - Every `ProductVariant` match requires `active = true`, `currency = 'INR'`, `weight_g > 0`, and `price_paise >= 0`.
  - Multi-value `attr=code:v1,v2` clauses targeting `variant_axis = true` are evaluated per-variant (`EXISTS (SELECT 1 FROM variant_attribute_values ...)`), preventing false positives from attributes split across different variants of the same product.
  - Unsupported stock/availability filter flags (`?availability`, `?inStock`) reject deterministically with `422 VALIDATION_FAILED` until Phase 4A+ inventory exists.
  - `CatalogCursorCodec.encodeTyped` signs `(scope, tenantId, SHA-256(filterFingerprint), sortMode, primaryKey, secondaryKey, id)` using HMAC-SHA256 for `NEWEST`, `PRICE_ASC`, `PRICE_DESC`, and `RELEVANCE`.

## 3. Storefront Configuration, Themes, Pages & Safe Media (`V021`)

- **Module Boundary Preservation:** `tenancy` publishes `TenantProvisionedEvent` inside provisioning transactions; `storefront` subscribes via `StorefrontProvisioningInitializer` to idempotently initialize a domain-neutral `EDITORIAL_DEFAULT` published theme and `home` page (`6` validated sections) without reversing the `storefront -> tenancy :: application` / `catalog :: application` DAG.
- **Fail-Closed Policy Pages & Schema Security:** Legal/policy pages (`privacy-policy`, `terms`, `refund-policy`, `shipping-policy`) are never auto-populated or fabricated—unauthored or `DRAFT` slugs return `404`. `StorefrontSchemaPolicy` enforces strict preset/color/font/layout allowlists, blocks `<script>`, HTML tags, inline handlers, `javascript:`/`data:`/`//` URLs, BiDi formatting characters, and arbitrary JSON keys/sizes.
- **Anonymous Public Access & Spoof Prevention:** `StorefrontSecurityConfigurer` permits explicit `HttpMethod.GET` routes under `/api/v1/storefront/**` only after `TrustedTenantContextPort` verifies an active/restricted published tenant host and explicitly rejects any client `X-Tenant-Id` header (`403 TENANCY_NOT_RESOLVED`). `/api/v1/storefront/media/{mediaId}` streams sanitized derivatives with `X-Content-Type-Options: nosniff`, `Content-Security-Policy: default-src 'none'`, and `Cache-Control: no-store`.
- **Variant-Bound Media Visibility:** `ProductSearchRepository` enforces across catalog search, detail galleries, collections, autocomplete, and `/api/v1/storefront/media/{mediaId}` that any published image with non-null `variant_id` is visible only while that specific variant remains `active = true`, `currency = 'INR'`, `weight_g > 0`, and `price_paise >= 0`.
