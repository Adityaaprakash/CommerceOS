# CommerceOS — PostgreSQL Database Design

Status: Phase 0 remediated logical design v0.2 (not executable DDL). Final Flyway migrations are authored and verified phase-by-phase. Target PostgreSQL 16/17 LTS (pinned in Phase 1A).

## 1. Conventions, Roles, and Multi-Tenant Isolation
- **Key & Type Conventions:** Application-generated `uuid` PKs, `timestamptz` UTC, `bigint` paise + `char(3)` `'INR'`, integer quantities, bounded `jsonb` only for versioned snapshots/schemas, `version bigint` for optimistic locking. Append-only tables (`stock_movements`, `order_status_history`, `audit_logs`, `platform_audit_logs`) revoke `UPDATE`/`DELETE` from `app_runtime`.
- **Composite Tenant Foreign Keys:** Every tenant-owned table has `tenant_id uuid NOT NULL REFERENCES tenants(id)` and `UNIQUE(tenant_id, id)`. Child tables use `FOREIGN KEY (tenant_id, parent_id) REFERENCES parent(tenant_id, id)` (`MATCH SIMPLE` allows intentional optional nullable FKs such as guest `orders.customer_id`; explicit `CHECK` guards enforce non-nullability where required).
- **Least-Privilege Roles & RLS (`ADR-002`):**
  1. `migration_owner`: executes Flyway DDL only; never used at runtime.
  2. `app_runtime`: non-owner, **NO `BYPASSRLS`** privilege. Every tenant table has `ENABLE ROW LEVEL SECURITY` and `FORCE ROW LEVEL SECURITY` with `USING` and `WITH CHECK` policies matching `tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid`.
  3. `rls_lookup_owner`: owns narrowly scoped **`SECURITY DEFINER`** SQL functions (`SET search_path = pg_catalog, public`, `REVOKE ALL FROM PUBLIC`, `GRANT EXECUTE TO app_runtime`, validated parameters) strictly for exact pre-tenant lookups:
     - `resolve_verified_domain(p_host text)` -> `(tenant_id, status, storefront_published, tls_status)`
     - `list_merchant_memberships(p_merchant_user_id uuid)` -> authorized `(tenant_id, slug, name, system_role, extra_permissions, status)`
     - `resolve_staff_invitation(p_token_hash text)` -> `(tenant_id, invitation_id, email, system_role, expires_at)`
     - `resolve_webhook_connection(p_provider text, p_connection_ref text)` -> `(tenant_id, connection_id, connection_type, external_account_id)`
- **Transaction Guard:** `app_runtime` sets `set_config('app.tenant_id', :tenantId, true)` **only inside an active DB transaction** (`BEGIN ... COMMIT`). Calling tenant queries with `autocommit=on` or missing `app.tenant_id` fails closed (zero rows / application error).

## 2. Logical Entity Inventory
`G` = Global non-RLS table. `U` = unique constraint (tenant-scoped unless `G`). Common columns (`id`, `tenant_id` on non-G tables, `created_at`, `updated_at`) omitted for readability unless constrained.

### Global Identity, Tenancy & Platform Tables (`G`)
| Table | Essential columns & constraints |
|---|---|
| `merchant_users` (G) | `normalized_email` U, `password_hash`, `display_name`, `status`, `verified_at`, `last_login_at` |
| `merchant_sessions` (G) | `merchant_user_id` FK, `token_hash` U, `auth_state` (`AUTHENTICATED\|MFA_CHALLENGE\|MFA_ENROLL_REQUIRED`), `mfa_verified_at`, `last_seen_at`, `expires_at` (idle), `absolute_expires_at`, `revoked_at`, `rotation_family` |
| `merchant_verification_tokens` (G) | `merchant_user_id` FK, `purpose`, `token_hash` U, `expires_at`, `consumed_at` |
| `merchant_mfa_factors` (G) | `merchant_user_id` FK, `type` (`TOTP\|WEBAUTHN`), `encrypted_secret`, `verified_at`, `recovery_code_hashes jsonb` |
| `platform_users` (G) | `normalized_email` U, `password_hash`, `display_name`, `status`, `last_login_at` (completely isolated from merchants/shoppers) |
| `platform_sessions` (G) | `platform_user_id` FK, `token_hash` U, `auth_state`, `mfa_verified_at`, `last_seen_at`, `expires_at`, `absolute_expires_at`, `revoked_at`, `rotation_family` |
| `platform_mfa_factors` (G) | `platform_user_id` FK, `type`, `encrypted_secret`, `verified_at`, `recovery_code_hashes jsonb` |
| `tenants` (G) | `slug` U, `name`, `status` (`PROVISIONING\|ACTIVE\|RESTRICTED\|SUSPENDED\|ARCHIVED`), `storefront_published boolean`, `timezone`, `currency` (`'INR'`), `provision_key` U |
| `reserved_subdomains` (G) | `slug` U, `original_tenant_id` FK, `reserved_reason`, `recoverable_via_kyc boolean` (`ADR-012`) |
| `tenant_domains` (G) | `tenant_id` FK, `normalized_host` U, `domain_type` (`SUBDOMAIN\|CUSTOM`), `challenge_hash`, `status` (`PENDING\|VERIFIED\|DISCONNECTED`), `verified_at`, `tls_status`, `primary_flag`; partial U `(tenant_id) WHERE primary_flag AND status = 'VERIFIED'` |
| `plans` (G) | `code`, `version`, `name`, `monthly_price_paise`, `currency`, `status`; U `(code, version)` |
| `entitlements` (G) | `plan_id` FK, `feature_code`, `limit_value`, `enabled`; U `(plan_id, feature_code)` |
| `support_grants` (G) | `operator_id` FK `platform_users`, `target_tenant_id` FK `tenants`, `ticket_ref`, `reason`, `scopes text[]`, `approved_by` FK `platform_users`, `expires_at`, `revoked_at` |
| `platform_audit_logs` (G) | `actor_id`, `actor_type`, `action`, `resource`, `target_tenant_id` nullable, `result`, `safe_diff jsonb`, `occurred_at`, `correlation_id`; append-only |
| `platform_webhook_events` (G) | `provider`, `provider_event_id`, `payload_hash`, `encrypted_payload`, `status`, `received_at`, `attempts`, `next_retry_at`; U `(provider, provider_event_id)` |
| `platform_outbox_events` (G) | `event_id` U, `aggregate_type`, `aggregate_id`, `aggregate_version`, `type`, `schema_version`, `safe_payload jsonb`, `available_at`, `state`, `attempts`, `lease_until` |
| `platform_processed_events` (G) | `consumer`, `event_id`, `processed_at`; U `(consumer, event_id)` |
| `platform_idempotency_records` (G) | `actor_scope`, `operation`, `key_hash`, `request_hash`, `resource_id`, `response_state`, `expires_at`; U `(actor_scope, operation, key_hash)` |

### Tenant-Scoped Tables (RLS `FORCE` Enabled)
| Module / Table | Essential columns, scoped constraints & checks |
|---|---|
| `shopper_identities` | `normalized_email` U, `password_hash`, `status`, `verified_at`, `last_login_at` (strictly per-tenant `ADR-003`) |
| `shopper_sessions` | `shopper_identity_id` scoped FK, `token_hash` U, `last_seen_at`, `expires_at`, `absolute_expires_at`, `revoked_at`, `rotation_family` |
| `shopper_verification_tokens` | `shopper_identity_id` nullable scoped FK, `normalized_email`, `purpose` (`VERIFY_EMAIL\|RESET_PASSWORD\|GUEST_TRACKING_OTP\|PRIVACY_VERIFY`), `token_hash` U, `expires_at`, `consumed_at` |
| `tenant_settings` | `legal_name`, `support_email`, `support_phone`, `grievance_officer_name`, `grievance_officer_contact`, `gst_registration_type` (`UNREGISTERED\|REGULAR\|COMPOSITION`), `gstin` nullable (`chk_tenant_settings_gstin_format`, `chk_tenant_settings_gst_mode_consistency`), `registered_state_code` (`chk_tenant_settings_registered_state_code`), `tax_inclusive_pricing`, `fiscal_series`, `shipping_settings_version`, `reservation_ttl_minutes`, `cod_enabled` (`boolean NOT NULL DEFAULT false`, `V037`), `brand_defaults jsonb`, `version >= 1` (`V032`); U `(tenant_id)` |
| `memberships` | `merchant_user_id` G FK, `system_role` (`OWNER\|MANAGER\|CATALOG\|FULFILMENT\|FINANCE`), `extra_permissions text[]`, `status`, `invited_by`; U `(tenant_id, merchant_user_id)` |
| `staff_invitations` | `normalized_email`, `system_role`, `extra_permissions text[]`, `invited_by`, `token_hash` U, `status` (`PENDING\|ACCEPTED\|REVOKED\|EXPIRED`), `expires_at`, `accepted_at`; partial U `(tenant_id, normalized_email) WHERE status = 'PENDING'` |
| `onboarding_states` | `checklist jsonb`, `test_checkout_verified_at`, `live_payment_verified_at`, `published_at`; U `(tenant_id)` |
| `size_guides` | `code` U, `title`, `unit_default` (`CM\|IN`), `measurements jsonb`, `fit_notes`, `active` |
| `products` | `title`, `slug` U, `description`, `status` (`DRAFT\|PUBLISHED\|ARCHIVED`), `tax_class`, `hsn_code`, `country_of_origin`, `cod_allowed boolean`, `size_guide_id` optional scoped FK, `size_guide_override jsonb`, `search_vector tsvector`, `published_at`, `version` |
| `attributes` | `code` U, `label`, `type`, `filterable`, `variant_axis` |
| `attribute_values` | `attribute_id` scoped FK, `code`, `label`; U `(tenant_id, attribute_id, code)` |
| `product_attribute_values` | `product_id`, `attribute_value_id` scoped FKs; U pair |
| `product_variants` | `product_id` scoped FK, `sku` U, `option_signature`, `price_paise` >= 0, `compare_at_paise` nullable >= `price_paise`, `currency`, `active`, `weight_g` > 0, `dimensions jsonb`, `version`; U `(tenant_id, product_id, option_signature)` |
| `variant_attribute_values` | `variant_id`, `attribute_value_id` scoped FKs; U pair; enforce one value per axis |
| `addon_definitions` | `code` U, `type` (`TEXT\|NUMBER\|OPTION_COMPONENT`), `label`, `price_paise` >= 0, `validation_schema jsonb`, `component_variant_id` optional scoped FK `product_variants`, `active` |
| `product_addons` | `product_id`, `addon_id` scoped FKs, `constraints jsonb`; U pair |
| `product_images` | `product_id` scoped FK, `variant_id` optional scoped FK, `object_key`, `quarantine_key`, `alt_text`, `sort_order`, `status` (`UPLOADING\|QUARANTINED\|SCANNING\|PUBLISHED\|REJECTED`), `checksum` |
| `categories` | `parent_id` optional self scoped FK, `slug` U, `title`, `sort_order`, `active`; prevent cycles |
| `product_categories` | `product_id`, `category_id` scoped FKs; U pair |
| `collections` | `slug` U, `title`, `description`, `status`, `revision` |
| `collection_products` | `collection_id`, `product_id` scoped FKs, `position`; U pair |
| `stock_locations` | `code` U, `name`, `address_line1`, `address_line2`, `city`, `state_code`, `postal_code`, `country_code` (`'IN'`), `active`, `version`; partial U single active in v1 |
| `inventory_items` | `variant_id`, `location_id` scoped FKs, `on_hand`, `reserved`, `allocated`, `quarantine`, `threshold`, `low_stock_alert_active`, `version`; U `(tenant_id, variant_id, location_id)`; CHECK `>=0` and `on_hand >= reserved + allocated`; partial index `(on_hand - reserved - allocated) <= threshold` |
| `stock_movements` | `inventory_id` scoped FK, `type`, `delta_on_hand`, `delta_reserved`, `delta_allocated`, `delta_quarantine`, `resulting_on_hand`, `resulting_reserved`, `resulting_allocated`, `resulting_quarantine`, `reference_type`, `reference_id`, `actor_type`, `actor_id`, `operation_key` U, `reason`, `occurred_at`; append-only (`SELECT, INSERT` only for `app_runtime`) |
| `inventory_adjustments` | `inventory_id`, `movement_id` scoped FKs, `reason_code`, `operation_key` U, SHA-256 `request_hash`, `actor_id`, `inventory_version_after`, `threshold_after`, `low_stock_alert_active`, `low_stock_alert_triggered`, `low_stock_event_id`; append-only (`SELECT, INSERT` only for `app_runtime`), `FORCE RLS` |
| `stock_reservation_groups` | Logical whole-reservation lock header (`operation_key` U per tenant, SHA-256 `request_hash`, optional `order_id`, `status` `ACTIVE\|ALLOCATED\|RELEASED\|EXPIRED`, `expires_at`, `resolved_at`), `FORCE RLS` |
| `stock_reservations` | `reservation_id` scoped FK -> `stock_reservation_groups`, `order_id`, `order_item_id`, `order_item_addon_id` nullable (composite FKs attached in `6A`), `inventory_id` scoped FK, aggregated `quantity` > 0 (`uk_stock_reservations_group_inventory`), `status`, `expires_at`, `operation_key` U, `FORCE RLS` |
| `customers` | `shopper_identity_id` optional scoped FK, `normalized_email` nullable (erased), `display_name`, `phone`, `status` (`ACTIVE\|DISABLED\|ANONYMIZED`), `marketing_consent`, `anonymized_at`, `version`; partial U `(tenant_id, shopper_identity_id) WHERE shopper_identity_id IS NOT NULL`; `pg_trgm` GIN indexes; `FORCE RLS`; `SELECT, INSERT, UPDATE` only for `app_runtime` (`V029`) |
| `customer_addresses` | `customer_id` scoped FK, `recipient_name`, `phone` (`^[6-9][0-9]{9}$`), `line1`, `line2`, `city`, `state_code`, `postal_code` (`^[1-9][0-9]{5}$`), `country` (`'IN'`), `default_flag`, `version`; partial U single default per customer; `FORCE RLS`; `SELECT, INSERT, UPDATE, DELETE` for `app_runtime` (`V030`) |
| `privacy_requests` | `customer_id`, `shopper_identity_id` optional scoped FKs, `requester_email` nullable (scrubbed), `requester_ref_hash` (SHA-256), `type` (`ACCESS\|EXPORT\|CORRECTION\|DELETE`), `status` (`REQUESTED\|VERIFIED\|PROCESSING\|COMPLETED\|REJECTED`), `verification_method`, `operation_key` U, `request_hash`, `requested_details jsonb`, `due_at`, `decision` (`APPROVED\|FULFILLED\|REJECTED\|DEFERRED_DOWNSTREAM`), `decision_reason`, `processed_by`, `export_object_key`, `export_expires_at`, `propagation_summary jsonb`; partial U active `(tenant_id, customer_id, type)`; `FORCE RLS`; `SELECT, INSERT, UPDATE` only for `app_runtime` (`V031`) |
| `carts` | `customer_id` optional scoped FK, `guest_token_hash` optional (`^[0-9a-f]{64}$`), `status` (`ACTIVE\|MERGED\|CONVERTED\|EXPIRED`), `applied_coupon_code` optional (`^[A-Z0-9][A-Z0-9_-]{2,31}$`), `merged_into_cart_id` optional self scoped FK, `merged_at`, `anonymized_at`, `expires_at`, `version >= 1`; `chk_carts_owner_exclusive` (`customer_id` XOR `guest_token_hash`, or `EXPIRED` + `anonymized_at IS NOT NULL`), `chk_carts_merge_metadata`, partial U `uk_carts_tenant_active_customer`, partial U `uk_carts_tenant_guest_token`, `FORCE RLS`, `SELECT, INSERT, UPDATE` only for `app_runtime` (`V035`, zero `DELETE`) |
| `cart_items` | `cart_id`, `product_id`, `variant_id` scoped FKs, `configuration jsonb` (`array`), `configuration_hash` (`^[0-9a-f]{64}$`), `quantity` (`1..50`), `version >= 1`; U `uk_cart_items_configured_line` `(tenant_id, cart_id, variant_id, configuration_hash)`, `FORCE RLS`, `SELECT, INSERT, UPDATE, DELETE` for `app_runtime` (`V035`) |
| `tax_rules` | `tax_class` (`STANDARD\|REDUCED\|EXEMPT\|ZERO_RATED`), `hsn_code` (4/6/8 digits nullable), `min_unit_price_paise` >= 0, `max_unit_price_paise` nullable >= min, `gst_rate_bps` (`0..10000`, strictly `0` for `EXEMPT`/`ZERO_RATED`), `effective_from`, `effective_to` nullable > `effective_from`, `status` (`DRAFT\|ACTIVE\|ARCHIVED`), `version >= 1`; partial U `uk_tax_rules_active_exact`, `FORCE RLS`, `SELECT, INSERT, UPDATE` only for `app_runtime` (`V032`, zero `DELETE`) |
| `coupons` | `normalized_code` (`^[A-Z0-9][A-Z0-9_-]{2,31}$`), `name`, `description` nullable, `discount_type` (`FIXED\|PERCENTAGE\|FREE_SHIPPING`), `discount_amount_paise`, `discount_rate_bps` (`1..10000`), `max_discount_paise`, `min_subtotal_paise`, `currency` (`'INR'`), `valid_from`, `valid_until` nullable > `valid_from`, `usage_cap >= 1`, `per_customer_cap >= 1` (`chk_coupons_per_customer_verified`), `applies_to_all`, `verified_customer_required`, `status` (`DRAFT\|ACTIVE\|ARCHIVED`), `version >= 1`; partial U `uk_coupons_tenant_active_code` WHERE `status IN ('DRAFT','ACTIVE')`, `FORCE RLS`, `SELECT, INSERT, UPDATE` only for `app_runtime` (`V033`, zero `DELETE`) |
| `promotion_rules` | `coupon_id`, optional `product_id` / `collection_id` composite tenant FKs, `rule_type` (`INCLUDE_PRODUCT\|EXCLUDE_PRODUCT\|INCLUDE_COLLECTION\|EXCLUDE_COLLECTION`); `chk_promotion_rules_target`, `uk_promotion_rules_product`, `uk_promotion_rules_collection`, `FORCE RLS`, `SELECT, INSERT, UPDATE, DELETE` for `app_runtime` (`V033`) |
| `coupon_counters` | `coupon_id` composite FK, `counter_scope` (`GLOBAL\|CUSTOMER`), `verified_customer_key` nullable (`chk_coupon_counters_scope_key`), `reserved_count >= 0`, `redeemed_count >= 0` (ordinary `overage_flag = false` redemptions), `overage_redeemed_count >= 0` (additive `ADR-011` `overage_flag = true` late-capture redemptions), `version >= 1`; partial U `uk_coupon_counters_global` & `uk_coupon_counters_customer`, `FORCE RLS`, `SELECT, INSERT, UPDATE` only for `app_runtime` (`V034`, zero `DELETE`) |
| `coupon_redemptions` | `coupon_id` composite FK, optional `customer_id` composite FK, `verified_customer_key`, nullable `order_id` (composite FK attached in `6A`), `operation_key` U `(tenant_id, operation_key)`, SHA-256 `request_hash`, immutable snapshot fields (`coupon_code_snapshot`, `coupon_version_snapshot`, `discount_type_snapshot`, `eligible_basis_paise`, `discount_amount_paise`, `currency`), `state` (`RESERVED\|REDEEMED\|RELEASED\|EXPIRED`), `overage_flag`, `release_reason`, `anonymized_at`, `reserved_at`, `expires_at`, `redeemed_at`, `released_at`, `expired_at`, `version >= 1`; partial U `uk_coupon_redemptions_active_order`, partial expiry `idx_coupon_redemptions_expiry`, `FORCE RLS`, `SELECT, INSERT, UPDATE` only for `app_runtime` (`V034`, zero `DELETE`) |
| `checkout_quotes` | `cart_id` scoped FK, `cart_version >= 1`, `customer_id` optional scoped FK, `guest_cart_token_hash` nullable (`^[0-9a-f]{64}$`), `chk_checkout_quotes_owner` (`customer_id` XOR `guest_cart_token_hash`), `coupon_id` optional scoped FK, `shipping_zone_id` optional scoped FK, `currency` (`'INR'`), `components jsonb` (`object`), `cod_fee_paise >= 0`, `grand_total_paise >= 0`, `address_snapshot jsonb` (`object`), `policy_version >= 1`, `created_at`, `expires_at > created_at`, `quote_hash` (`^[0-9a-f]{64}$`), `status` (`ACTIVE\|EXPIRED\|INVALIDATED`), `invalidated_at`, `uk_checkout_quotes_tenant_id`, partial expiry `idx_checkout_quotes_active_expiry`, partial customer `idx_checkout_quotes_customer`, `FORCE RLS`, `SELECT, INSERT, UPDATE` only for `app_runtime` (`V036`, zero `DELETE`) |
| `orders` | `display_number` U, `customer_id` optional scoped FK, `quote_id` optional scoped FK, `parent_order_id` optional self scoped FK, `exchange_id` optional, `is_test boolean`, `guest_access_hash`, `contact_snapshot jsonb`, `address_snapshot jsonb`, `policy_snapshot jsonb`, `currency`, `subtotal_paise`, `discount_paise`, `tax_paise`, `shipping_paise`, `cod_fee_paise`, `grand_total_paise`, `status` (`PENDING_PAYMENT\|CONFIRMED\|PROCESSING\|COMPLETED\|CANCELLED\|EXPIRED\|RTO_RETURNED`), `exception_flag boolean`, `version` |
| `order_items` | `order_id` scoped FK, `variant_id` scoped FK, `sku_snapshot`, `title_snapshot`, `options_snapshot jsonb`, `hsn_code`, `ordered_qty`, `allocated_qty`, `cancelled_qty`, `shipped_qty`, `delivered_qty`, `returned_qty`, `replacement_qty`, `refunded_qty`, `unit_price_paise`, `addon_total_paise`, `discount_paise`, `taxable_paise`, `cgst_paise`, `sgst_paise`, `igst_paise`, `shipping_paise`; CHECK `>= 0` & quantity hierarchy |
| `order_item_addons` | `order_item_id` scoped FK, `addon_definition_id` optional scoped FK, `type`, `label_snapshot`, `input_value`, `price_paise`, `tax_paise`, `component_variant_id_snapshot` optional scoped FK |
| `order_status_history` | `order_id` scoped FK, `prior_status`, `new_status`, `actor`, `reason`, `occurred_at`, `correlation_id`; append-only |
| `sequence_counters` | `series_type` (`ORDER\|INVOICE\|CREDIT_NOTE`), `fiscal_series`, `next_number`; U `(tenant_id, series_type, fiscal_series)` |
| `invoices` | `order_id` scoped FK, `type` (`INVOICE\|CREDIT_NOTE`), `original_invoice_id` optional self scoped FK, `fiscal_series`, `invoice_number`, `snapshot jsonb`, `issued_at`, `object_key`; U `(tenant_id, fiscal_series, invoice_number)` |
| `cancellation_requests` | `order_id` scoped FK, `requester_type`, `reason`, `items_snapshot jsonb`, `status` (`AUTO_APPROVED\|PENDING_REVIEW\|APPROVED\|REJECTED`), `reviewed_by`, `reviewed_at` |
| `payment_connections` | `connection_ref` U, `provider`, `mode` (`TEST\|LIVE`), `external_account_id`, `encrypted_credentials`, `encrypted_webhook_secret`, `status` (`ACTIVE\|DISABLED`) |
| `payment_attempts` | `order_id` scoped FK, `connection_id` scoped FK, `local_operation_key` U, `provider_order_id`, `state` (`CREATED\|INITIATING\|PENDING\|AUTHORIZED\|CAPTURED\|FAILED\|EXPIRED`), `expected_amount_paise`, `currency`, `lease_until`, `expires_at`; partial U `(tenant_id, connection_id, provider_order_id) WHERE provider_order_id IS NOT NULL` |
| `transactions` | `attempt_id`, `connection_id` scoped FKs, `provider_payment_id`, `type`, `amount_paise`, `currency`, `provider_state`, `occurred_at`; U `(tenant_id, connection_id, provider_payment_id, type)` |
| `cod_collections` | `order_id` scoped FK U, `expected_amount_paise`, `collected_amount_paise`, `status` (`DUE\|COLLECTED\|RECONCILED\|FAILED\|RETURNED`), `remittance_ref`, `reconciled_at` |
| `refunds` | `order_id` scoped FK, `transaction_id` optional scoped FK, `cod_collection_id` optional scoped FK, `return_request_id` optional scoped FK, `refund_channel` (`GATEWAY\|BANK_TRANSFER\|UPI_PAYOUT`), `operation_key` U, `provider_refund_id`, `amount_paise` > 0, `status` (`REQUESTED\|SUBMITTED\|SUCCEEDED\|FAILED`), `reason`, `initiated_by` |
| `refund_items` | `refund_id` scoped FK, `order_item_id` optional scoped FK, `component_type` (`ITEM\|SHIPPING\|COD_FEE`), `quantity` >= 0, `amount_paise` > 0 |
| `webhook_events` | `connection_id` scoped FK, `provider`, `provider_event_id`, `event_type`, `payload_hash`, `encrypted_payload`, `status`, `received_at`, `attempts`, `next_retry_at`, `processed_at`; U `(tenant_id, provider, connection_id, provider_event_id)` |
| `shipping_connections` | `connection_ref` U, `provider`, `external_account_id`, `encrypted_credentials`, `encrypted_webhook_secret`, `status` |
| `shipping_zones` | `name` (`uk_shipping_zones_tenant_name`), `postal_rules jsonb` (`object`), `method` (`FLAT\|WEIGHT_SLAB`), `rate_rules jsonb` (`object`), `cod_rules jsonb` (`object`), `active`, `version >= 1`, `created_at`, `updated_at >= created_at`, `uk_shipping_zones_tenant_id`, partial active `idx_shipping_zones_active`, `FORCE RLS`, `SELECT, INSERT, UPDATE` only for `app_runtime` (`V036`, zero `DELETE`) |
| `shipments` | `order_id` scoped FK, `carrier`, `provider_shipment_id`, `tracking_number`, `state` (`DRAFT\|PACKED\|SHIPPED\|DELIVERED\|DELIVERY_EXCEPTION\|RTO\|RETURNED_TO_ORIGIN`), `operation_key` U, `charge_paise`, `shipped_at`, `delivered_at` |
| `shipment_items` | `shipment_id`, `order_item_id` scoped FKs, `quantity` > 0; U pair; `order_id` composite consistency enforced |
| `tracking_events` | `shipment_id` scoped FK, `provider_event_key`, `mapped_state`, `raw_status`, `event_at`; U `(tenant_id, shipment_id, provider_event_key)` |
| `return_requests` | `order_id` scoped FK, `requester_type`, `reason`, `status` (`REQUESTED\|APPROVED\|REJECTED\|IN_TRANSIT\|RECEIVED\|INSPECTED\|RESOLVED\|CANCELLED`), `policy_snapshot jsonb`, `evidence_keys jsonb`, `decision`, `resolved_at` |
| `return_items` | `return_id`, `order_item_id` scoped FKs, `quantity` > 0, `inspection_state` (`PENDING\|RESTOCKABLE\|QUARANTINE`), `restock_qty` >= 0, `reason` |
| `exchanges` | `return_item_id`, `replacement_order_id` scoped FKs, `target_variant_id` scoped FK, `quantity` > 0, `status`, `operation_key` U |
| `subscriptions` | `plan_id` G FK, `state`, `external_subscription_id`, `period_start`, `period_end`, `trial_end`, `grace_end`, `version`; partial U active per tenant |
| `billing_invoices` | `subscription_id` scoped FK, `external_invoice_id`, `merchant_gstin`, `place_of_supply`, `amount_paise`, `tax_paise`, `currency`, `state`; U `(tenant_id, external_invoice_id)` |
| `usage_counters` | `entitlement_key`, `period`, `current_value` >= 0, `version`; U `(tenant_id, entitlement_key, period)` |
| `themes` | `preset_code`, `revision`, `status`, `settings jsonb`; U `(tenant_id, revision)`; partial U single `PUBLISHED` |
| `pages` | `slug`, `revision_id` nullable, `title`, `seo jsonb`, `status`; U `(tenant_id, revision_id, slug)` |
| `page_sections` | `page_id` scoped FK, `type`, `position`, `props jsonb`, `schema_version`; U `(tenant_id, page_id, position)` |
| `commerce_events` | `event_id` U, `type`, `anonymous_session_ref`, `customer_id` optional, `occurred_at`, `payload jsonb` |
| `daily_metrics` | `day`, `timezone`, `definition_version`, `metrics jsonb`; U `(tenant_id, day, timezone, definition_version)` |
| `audit_logs` | `actor_id`, `actor_type`, `support_grant_id` optional, `action`, `resource`, `result`, `safe_diff jsonb`, `occurred_at`, `correlation_id`; append-only |
| `outbox_events` | `event_id` U, `aggregate_type`, `aggregate_id`, `aggregate_version`, `type`, `schema_version`, `safe_payload jsonb`, `available_at`, `state`, `attempts`, `lease_until` |
| `processed_events` | `consumer`, `event_id`, `processed_at`; U `(tenant_id, consumer, event_id)` |
| `notification_logs` | `event_id`, `channel`, `recipient_ref`, `template_version`, `status`, `provider_ref`, `attempt_count`; U `(tenant_id, event_id, channel, recipient_ref)` |
| `idempotency_records` | `actor_scope`, `operation`, `key_hash`, `request_hash`, `resource_id`, `response_state`, `expires_at`; U `(tenant_id, actor_scope, operation, key_hash)` |
| `export_jobs` | `requester_id`, `type`, `filters jsonb`, `status`, `object_key`, `expires_at`, `safe_error` |

## 3. Simplified Relationship Overview
```mermaid
erDiagram
 TENANT ||--o{ SHOPPER_IDENTITY : scopes
 TENANT ||--o{ MEMBERSHIP : grants
 MERCHANT_USER ||--o{ MEMBERSHIP : holds
 PRODUCT ||--o{ VARIANT : contains
 VARIANT ||--|| INVENTORY_ITEM : tracks
 ORDER ||--|{ ORDER_ITEM : snapshots
 ORDER_ITEM ||--o{ ORDER_ITEM_ADDON : snapshots
 ORDER_ITEM ||--o{ STOCK_RESERVATION : holds
 ORDER_ITEM_ADDON ||--o{ STOCK_RESERVATION : holds_component
 ORDER ||--o{ PAYMENT_ATTEMPT : attempts
 ORDER ||--o| COD_COLLECTION : settles
 PAYMENT_ATTEMPT ||--o{ TRANSACTION : records
 ORDER ||--o{ REFUND : refunds
 REFUND ||--|{ REFUND_ITEM : allocates
 ORDER ||--o{ SHIPMENT : dispatches
 RETURN_REQUEST ||--|{ RETURN_ITEM : inspects
 RETURN_ITEM ||--o{ EXCHANGE : triggers
 ORDER ||--o| EXCHANGE : replacement_for
```

## 4. Critical Indexes & Concurrency Patterns
- **Indexes:** Composite `(tenant_id, status, created_at DESC, id)` on orders/products/returns; `(tenant_id, sku)` and `(tenant_id, slug)` unique; GIN index on `products.search_vector` + `pg_trgm` GIN index on published `products.title` and `product_variants.sku` for `/search/suggestions`; partial indexes on `stock_reservation_groups(tenant_id, expires_at, id) WHERE status = 'ACTIVE'`, `stock_reservations(expires_at) WHERE status = 'ACTIVE'`, `outbox_events(available_at) WHERE state IN ('PENDING', 'FAILED')`, `webhook_events(next_retry_at) WHERE status = 'RETRYING'`, and `payment_attempts(expires_at) WHERE state IN ('CREATED', 'INITIATING', 'PENDING')`.
- **Sorted Locking + Conditional Update Pattern (`BR-INV-02`):**
```sql
-- Inside active TX after set_config('app.tenant_id', :tenantId, true)
SELECT id FROM inventory_items
 WHERE tenant_id = :tenantId AND id = ANY(:sortedInventoryIds)
 ORDER BY id FOR UPDATE;

UPDATE inventory_items
   SET reserved = reserved + :qty, version = version + 1
 WHERE tenant_id = :tenantId AND id = :inventoryId
   AND :qty > 0 AND on_hand - reserved - allocated >= :qty
 RETURNING id, version;
```
Zero updated rows rolls back the entire transaction cleanly.

## 5. Migrations, Retention & Backups
Flyway `V001__foundation.sql` forward-only additive expand/contract migrations, tested cleanly in CI against real PostgreSQL. Automated retention purge workers remove expired sessions/tokens (`30d`), `idempotency_records` (`7d`), processed `outbox_events` (`30d`), and raw `webhook_events` payloads (`30d`, redacted). Paid `orders`, `invoices`, `transactions`, and `refunds` are never hard-deleted (retention governed by validated legal schedule `R-05`). PITR target `RPO <= 1h`, `RTO <= 4h`, verified by isolated restore drills.
