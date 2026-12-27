# CommerceOS — Phase 9G Report (Settings, Tax, Payment & Shipping Integrations)

Last updated: 2026-12-26 | Scope: **Phase 9G.1–9G.3** (frontend-only against verified existing Milestone II controllers; zero backend Java or Flyway changes)

## Verified Backend Contract Matrix

| Route / Checkpoint | Existing Backend Endpoint(s) | Permission & Security Controls | Notes |
|---|---|---|---|
| `/settings` (9G.1) | `GET/PATCH /api/v1/merchant/settings` (`If-Match` required) | `STORE_SETTINGS_MANAGE` (plus `TAX_MANAGE` if touching any tax field); `TENANT_SETTINGS_UPDATED` masks GSTIN | Currency (`INR`), country (`IN`), slug, and tenant lifecycle are platform-managed / read-only |
| `/settings` (9G.1) | `GET/POST /api/v1/merchant/tax-rules`, `GET/PATCH /api/v1/merchant/tax-rules/{taxRuleId}` (`If-Match`) | `TAX_MANAGE`; advisory-locked overlap check (`409`); forward-only immutability on active effective rules; keyset HMAC cursor | Ancillary shipping/COD tax rules are referenced via `rate_rules.shippingTaxRuleId` & `cod_rules.taxRuleId` (`9G.3`) |
| `/payments` (9G.2) | `GET /api/v1/merchant/integrations/payments`, `GET /{id}`, `PUT`, `POST /test?mode=`, `POST /{id}/disable` | `INTEGRATIONS_MANAGE` (`OWNER`-only) + backend step-up MFA + `If-Match` on rotate/disable; unresolved attempts/refunds block `externalAccountId` change & disable | Store COD switch lives on `PATCH /merchant/settings` (`codEnabled`); `REAL_RAZORPAY_TEST_VERIFICATION_PENDING` |
| `/shipping` (9G.3) | `GET/POST/PATCH /api/v1/merchant/shipping-zones` (`If-Match`), `GET/PUT/POST /test/POST /{id}/disable /api/v1/merchant/integrations/shipping` | `INVENTORY_MANAGE` for zones; `INTEGRATIONS_MANAGE` (`OWNER`-only) + backend step-up MFA + `If-Match` for Shiprocket connections | Exposes `shippingTaxRuleId` & `cod_rules.taxRuleId` linkage discovered during 9G.1; `REAL_SHIPROCKET_VERIFICATION_PENDING` |

## Checkpoint Summary Matrix

| Checkpoint | Scope | Commit | Remote CI | Status |
|---|---|---|---|---|
| **9G.1** | `/settings`: store config, GST registration, mod-36 GSTIN check, tax rules CRUD/lifecycle | `874f6a9bad39f3c912639898d71e48fb7de9437a` | `52063994001` | **5/5 passed** (`LIVE_9G1_MERCHANT_SETTINGS_AND_TAX_OK`) |
| **9G.2** | `/payments`: Razorpay TEST/LIVE integration & credential security | `c5da2110ee2468840d372a32c28dd30e9cf57474` (supersedes `cfb5e9e` Gitleaks literal) | `52068145917` | **5/5 passed** (`LIVE_9G2_PAYMENT_INTEGRATIONS_SECURITY_OK`) |
| **9G.3** | `/shipping`: shipping zones/rates, ancillary GST rule selectors & Shiprocket integration | Pending commit | Pending push | Local verified (`LIVE_9G3_SHIPPING_CONFIGURATION_AND_INTEGRATION_OK`) |

## 9G.1 — Merchant Settings, Store Configuration, GST & Tax Rules

### Implementation Summary

- **API client exports (`packages/api-client/src/index.ts`):** Re-exported `MerchantSettingsResponse`, `UpdateMerchantSettingsRequest`, `TaxRuleResponse`, `TaxRulePageResponse`, `CreateTaxRuleRequest`, `UpdateTaxRuleRequest`, `GstRegistrationType`, and `TaxRuleStatus`.
- **Feature module (`apps/merchant-dashboard/src/features/settings/`):**
  - `api/settings-api.ts`: Tenant-scoped HTTP adapters with `If-Match` version forwarding.
  - `validation/settings-validation.ts`: Exact India state/UT GST code registry (`36` codes excluding `97`), mod-36 GSTIN check-digit validation mirroring `GstinValidator.java`, integer basis-point GST conversion (`BigInt` arithmetic), control/bidi character checks via char-code loops, separated store vs. GST PATCH builders (never mixing `gstin` and `clearGstin`), and forward-only tax-rule lock rules mirroring `TaxRuleInputPolicy.java`.
  - `components/StoreSettingsSection.tsx`: Platform-managed read-only summary (`INR`, `India (IN)`, store slug, shipping settings version), editable business/support/grievance fields, `reservationTtlMinutes` (`5..30`), store-wide `codEnabled`, dirty tracking, and `412 PRECONDITION_FAILED` reload recovery.
  - `components/GstSettingsSection.tsx`: Non-statutory CA/GST advisory banner, read-only masked GST view when lacking `TAX_MANAGE`, editable registration type/GSTIN/state/fiscal series/tax-inclusive pricing for dual-permission roles, explicit `Match state to GSTIN prefix` helper button, stock-origin state-match hint (`UNSUPPORTED_TAX_SCENARIO` v1 single-state rule), and `412` conflict reload recovery.
  - `components/TaxRulesSection.tsx` & `components/TaxRuleDialog.tsx`: Cursor-paginated GST tax rules table with HSN/tax-class/status filters, unclipped mobile empty state, create/edit/view-archived modal (keyed on rule ID + version), exact INR-to-paise band inputs, `409 CONFLICT` overlap handling, locked already-effective terms, prospective-only notice referencing Shipping & zones ancillary rule IDs, and `ConfirmDialog` archival.
  - `pages/SettingsPage.tsx` & `AppRouter.tsx`: Lazy-mounted `/settings` route (`SettingsPage` chunk `53.79 kB` / `15.09 kB` gzip) with per-section permission gates (`THEME_PUBLISH`-only roles make zero settings/tax-rule requests), tab-switch dirty confirmation guard, `beforeunload` warning, and contextual links to `/payments` and `/shipping`.

### Key Discoveries During Live Verification

1. **Stock origin state coupling (`422 UNSUPPORTED_TAX_SCENARIO`):** Kitroom's seeded stock location `kr-blr-01` is in Karnataka (`KA` / GST code `29`). Setting a different registered state code fails checkout quote calculation because multi-state GSTIN is unsupported in v1. Documented directly as field help text in `GstSettingsSection.tsx`.
2. **Ancillary charge GST rule linkage (`422 TAX_CONFIGURATION_MISSING`):** `CheckoutAncillaryTaxService` requires explicit `rate_rules.shippingTaxRuleId` and `cod_rules.taxRuleId` references when `REGULAR` GST is active with non-zero shipping/COD charges. Updated `TaxRulesSection.tsx` copy honestly and carried the linkage forward into the 9G.3 plan.
3. **RBAC enforcement (`OWNER`-only in backend):** Live probing confirmed `MANAGER`, `FINANCE`, `CATALOG`, and `FULFILMENT` each receive `403` on `GET /merchant/settings`, `PATCH /merchant/settings` (tax), and `GET /merchant/tax-rules`.

### Acceptance Matrix (`G01`–`G14`, `LIVE_9G1_MERCHANT_SETTINGS_AND_TAX_OK`)

| ID | Requirement | Verification | Result |
|---|---|---|---|
| G01 | Store settings load & save w/ `If-Match`, persisted across reload | `merchant-settings-tax-9g1.test.tsx`, `verify-9g1.mjs` | `PASS` |
| G02 | Store settings PATCH omits tax fields cleanly | Unit test + live save | `PASS` |
| G03 | GSTIN mod-36 checksum & state-prefix mismatch blocked; prefix-sync helper saves | Unit test + `verify-9g1.mjs` | `PASS` |
| G04 | `UNREGISTERED` clears GSTIN via `clearGstin: true` (mutually exclusive) | Unit test | `PASS` |
| G05 | Audit log records `gstinMasked` only; zero raw GSTIN leaked | `verify-9g1.mjs` SQL assertion | `PASS` |
| G06 | `412 PRECONDITION_FAILED` conflict detection & reload recovery | Unit test + `verify-9g1.mjs` | `PASS` |
| G07 | Dirty tab-switch `ConfirmDialog` & `beforeunload` guard | Unit test | `PASS` |
| G08 | Tax rules create, exact INR→paise & %→bps conversion, populated table | Unit test + `verify-9g1.mjs` | `PASS` |
| G09 | `409 CONFLICT` overlapping active rule handled cleanly | Unit test + `verify-9g1.mjs` | `PASS` |
| G10 | Forward-only immutability locks active effective terms; `ARCHIVED` read-only | Unit test + `verify-9g1.mjs` | `PASS` |
| G11 | Live quote reflects new 18% rule (`0` → `51986` paise at `1800 bps`); Order #1 unchanged (`0`) | `verify-9g1.mjs` | `PASS` |
| G12 | Permission isolation (`MANAGER`/`FINANCE`/`CATALOG`/`FULFILMENT` `403`, `THEME_PUBLISH` 0 calls, revoked `403`, suspended `403`) | Unit test + `verify-9g1.mjs` | `PASS` |
| G13 | Cross-tenant isolation (forged `X-Tenant-Id` `403`, Loomcraft tax rule lookup `404`) | `verify-9g1.mjs` | `PASS` |
| G14 | 5-tag `axe-core` `0` violations across `5` states, `8/8` widths `0` overflow, `0` storage, `0` console/page errors, persistent PG untouched | `verify-9g1.mjs`, `9g1-*.png` | `PASS` |

### Visual Inspection Notes

- Inspected `docs/evidence/phase-9g/9g1-store-settings-desktop.png`, `9g1-store-settings-mobile.png`, `9g1-tax-rules-desktop.png`, `9g1-tax-rules-mobile.png` (before & after fix), and `9g1-tax-rules-populated-desktop.png`.
- Remediated clipped mobile empty-state text inside `TaxRulesSection.tsx` horizontal scroll container and replaced disabled `UNREGISTERED` GSTIN placeholder with `"Not applicable while unregistered"`.

### Preserved External Open Gates

- `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP statutory sufficiency reviews, production KMS/S3/email infrastructure, field Core Web Vitals, Razorpay iframe accessibility, guest lost-response recovery, Phase `10D`/`10E` entitlements, and `1 low | 1 moderate` transitive npm advisories.

---

## 9G.2 — Payment Integrations, Protected Credentials, TEST/LIVE Mode & MFA

### Implementation Summary

- **API client exports (`packages/api-client/src/index.ts`):** Re-exported `ConfigurePaymentConnectionRequest`, `PaymentConnectionListResponse`, `PaymentConnectionTestResponse`, `PaymentConnectionView`, `PaymentProvider`, `PaymentMode`, `PaymentConnectionStatus`, and `PaymentConnectionValidationStatus`.
- **Feature module (`apps/merchant-dashboard/src/features/payments/`):**
  - `api/payments-api.ts`: Tenant-scoped adapters for list, get, upsert/rotate (`If-Match` omitted on create, required on rotate), health validation (`POST /test?mode=`), and disable (`If-Match` required).
  - `validation/payments-validation.ts`: Exact mirrors of `PaymentConnection.java` (`externalAccountId`, `rzp_test_` / `rzp_live_` mode-prefix enforcement, `12..128` secret lengths, control-character checks, and masked placeholder rejection blocking `****` / `REDACTED` / `••` submission).
  - `components/PaymentConnectionCard.tsx`: Distinct non-color `MODE: TEST` vs `MODE: LIVE` cards displaying sanitized metadata only (`connectionRef`, `externalAccountId`, `keyIdMasked`, webhook status flag, record/credential versions, `encryptionKeyId`, `lastValidatedAt`, safe validation error), production warning banner on `LIVE`, and permission-scoped actions.
  - `components/PaymentConnectionDialog.tsx`: Keyed remount dialog (`autoComplete="new-password"`, WCAG 3.3.8 paste enabled, accessible show/hide toggles), explicit `LIVE` acknowledgement checkbox, blank-retains-existing webhook secret grace-window note, immediate secret clearing on save/cancel/step-up-cancel/reload, `useStepUp({ forceFresh: true })` replay on `MFA_STEP_UP_REQUIRED`, and `412 PRECONDITION_FAILED` reload recovery.
  - `pages/PaymentsPage.tsx` & `AppRouter.tsx`: Lazy-mounted `/payments` route (`PaymentsPage` chunk `23.71 kB` / `7.44 kB` gzip) with `INTEGRATIONS_MANAGE` gating (`FINANCE` makes zero integration API calls and receives links to `/orders/reconciliation`), explicit COD boundary card pointing to `/settings` / `/shipping` / `/orders/reconciliation`, and honest `REAL_RAZORPAY_TEST_VERIFICATION_PENDING` notice (with `break-all` wrapping verified clean at `320px`).

### Acceptance Matrix (`G15`–`G22`, `LIVE_9G2_PAYMENT_INTEGRATIONS_SECURITY_OK`)

| ID | Requirement | Verification | Result |
|---|---|---|---|
| G15 | TEST/LIVE separation, mode-matched Key ID prefixes & masked placeholder rejection | `payment-integrations-9g2.test.tsx`, `verify-9g2.mjs` | `PASS` |
| G16 | Configure TEST with real backend step-up TOTP MFA replay | `payment-integrations-9g2.test.tsx`, `verify-9g2.mjs` | `PASS` |
| G17 | Secrets cleared on save/cancel/MFA-cancel/reload; zero plaintext in DOM, storage, or `audit_logs` | `payment-integrations-9g2.test.tsx`, `verify-9g2.mjs` | `PASS` |
| G18 | Synthetic gateway health check (`Test connection` -> `VERIFIED`) | `verify-9g2.mjs` | `PASS` |
| G19 | Rotation `412 PRECONDITION_FAILED` conflict & reload recovery | `payment-integrations-9g2.test.tsx`, `verify-9g2.mjs` | `PASS` |
| G20 | Unresolved-attempts disable block (`409 INVALID_TRANSITION`) & clean disable via `ConfirmDialog` | `payment-integrations-9g2.test.tsx`, `verify-9g2.mjs` | `PASS` |
| G21 | `FINANCE` & `MANAGER` `403` (zero integration fetches on `/payments` for `FINANCE`); forged `X-Tenant-Id` `403`; cross-tenant `404` | `payment-integrations-9g2.test.tsx`, `verify-9g2.mjs` | `PASS` |
| G22 | `3/3` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow (`320px` verified after `break-all` fix), `0` console/page errors, persistent PG untouched | `verify-9g2.mjs`, `9g2-*.png` | `PASS` |

### Visual Inspection Notes

- Inspected `docs/evidence/phase-9g/9g2-payments-desktop.png` and `docs/evidence/phase-9g/9g2-payments-mobile.png`: clear TEST vs LIVE separation, masked `rzp_test_****D301`, `"Secret stored (never re-exposed)"`, COD boundary card, zero overflow, zero raw secrets.
- **CI remediation (`cfb5e9e` -> `c5da211`):** Remote CI run `52067897516` failed Gitleaks only on a synthetic test literal in `payment-integrations-9g2.test.tsx`; replaced it with `"a".repeat(20)`, recorded the historical commit fingerprint in `.gitleaksignore`, pushed `c5da211`, and confirmed remote CI `52068145917` **`5/5` passed**.

---

## 9G.3 — Shipping Zones, Rates, Ancillary GST Rule Linkage & Shiprocket Integration

### Implementation Summary

- **API client exports (`packages/api-client/src/index.ts`):** Re-exported `ConfigureShippingConnectionRequest`, `CreateShippingZoneRequest`, `ShippingConnectionTestResponse`, `ShippingZonePageResponse`, `ShippingZoneResponse`, `UpdateShippingZoneRequest`, `ShippingRateMethod`, `ShippingProvider`, `ShippingMode`, `ShippingConnectionStatus`, and `ShippingConnectionValidationStatus`.
- **Feature module (`apps/merchant-dashboard/src/features/shipping/`):**
  - `api/shipping-api.ts`: Tenant-scoped adapters for shipping zone listing/CRUD (`If-Match` on PATCH) and Shiprocket connection list/get/upsert/rotate/test/disable (`If-Match` on rotate & disable).
  - `validation/shipping-validation.ts`: Unique 6-digit Indian PIN code validation (max 1,000, non-zero leading digit), flat vs. contiguous integer-gram weight-slab rules with exact INR-to-paise conversion, COD fee/min/max bounds, ancillary GST tax-rule UUID validation, masked Shiprocket email/secret placeholder rejection, and `LIVE` risk acknowledgement requirement.
  - `components/ShippingZonesSection.tsx` & `components/ShippingZoneDialog.tsx`: Cursor-paginated shipping zone table with unclipped mobile empty state, create/edit modal (keyed remount), flat/weight-slab rate inputs, ancillary `shippingTaxRuleId` & `codRules.taxRuleId` selectors (gated on `TAX_MANAGE`), `409` active PIN overlap handling, `412 PRECONDITION_FAILED` reload recovery, and `ConfirmDialog` activate/deactivate.
  - `components/ShippingConnectionCard.tsx` & `components/ShippingConnectionDialog.tsx`: Distinct non-color `MODE: TEST` vs `MODE: LIVE` cards displaying masked `emailMasked`, `"Password stored (never re-exposed)"`, webhook configured flag, record/credential versions, `encryptionKeyId`, and IST validation timestamp; keyed credential dialog (`autoComplete="new-password"`, paste enabled, accessible show/hide toggles, secret clearing on save/cancel/MFA-cancel/reload, `useStepUp({ forceFresh: true })` replay, and `412` reload recovery).
  - `pages/ShippingPage.tsx` & `AppRouter.tsx`: Lazy-mounted `/shipping` route (`ShippingPage` chunk `44.75 kB` / `12.56 kB` gzip) with independent `INVENTORY_MANAGE` and `INTEGRATIONS_MANAGE` tab gating, link to `/settings`, and honest `REAL_SHIPROCKET_VERIFICATION_PENDING` notice with `break-all` wrapping.

### Acceptance Matrix (`G23`–`G32`, `LIVE_9G3_SHIPPING_CONFIGURATION_AND_INTEGRATION_OK`)

| ID | Requirement | Verification | Result |
|---|---|---|---|
| G23 | Unique Indian PIN validation, contiguous integer-gram weight slabs & exact INR→paise | `shipping-integrations-9g3.test.tsx`, `verify-9g3.mjs` | `PASS` |
| G24 | Shipping zone create w/ flat `₹149.50` & COD `₹39.00` reflected in checkout quote (`14950`/`3900` paise); Order #1 unchanged (`6000` paise) | `verify-9g3.mjs` | `PASS` |
| G25 | Unserviceable PIN (`899999`) returns `serviceable: false`; active PIN overlap returns `409` | `shipping-integrations-9g3.test.tsx`, `verify-9g3.mjs` | `PASS` |
| G26 | Ancillary `shippingTaxRuleId` & `codRules.taxRuleId` dropdown selectors gated on `TAX_MANAGE` | `shipping-integrations-9g3.test.tsx` | `PASS` |
| G27 | Shiprocket TEST configure w/ real backend step-up TOTP MFA replay & masked metadata | `shipping-integrations-9g3.test.tsx`, `verify-9g3.mjs` | `PASS` |
| G28 | Zero plaintext Shiprocket password, webhook secret, or full email in DOM, storage, or `audit_logs` | `shipping-integrations-9g3.test.tsx`, `verify-9g3.mjs` | `PASS` |
| G29 | Synthetic Shiprocket connectivity check (`VERIFIED`) & `503` outage handled cleanly | `verify-9g3.mjs` | `PASS` |
| G30 | Rotation `412 PRECONDITION_FAILED` conflict & reload recovery; unresolved-operation `409` disable block & clean disable | `shipping-integrations-9g3.test.tsx`, `verify-9g3.mjs` | `PASS` |
| G31 | RBAC (`FULFILMENT` `403` zones/connections, `MANAGER` `403` connections, UI hides Shiprocket tab for `INVENTORY_MANAGE`-only); forged `X-Tenant-Id` `403`; cross-tenant `404` | `shipping-integrations-9g3.test.tsx`, `verify-9g3.mjs` | `PASS` |
| G32 | `5/5` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, `0` storage, `0` console/page errors, persistent PG untouched | `verify-9g3.mjs`, `9g3-*.png` | `PASS` |

### Visual Inspection Notes

- Inspected `docs/evidence/phase-9g/9g3-shipping-zones-desktop.png`, `9g3-shipping-zones-mobile.png`, `9g3-shiprocket-desktop.png`, and `9g3-shiprocket-mobile.png`: crisp zone table and TEST/LIVE Shiprocket cards, clear masked `sr****@commerceos.example`, `"Password stored (never re-exposed)"`, `Record v2 · Creds v1 · kek-v1`, zero horizontal overflow, zero raw secrets. (Note: `9g3-shiprocket-desktop.png` was captured full-page prior to scrolling back to `y=0`, so the sticky header overlaps the green verification banner in that PNG; `9g3-shiprocket-mobile.png` displays the full banner unobstructed.)

### External Open Gates Preserved

- `G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, India CA/GST & DPDP reviews, prod KMS/S3/email infra, field Core Web Vitals, Razorpay iframe a11y, guest lost-response recovery, Phase `10D`/`10E` entitlements, and `1 low | 1 moderate` transitive npm advisories.
