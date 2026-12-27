# CommerceOS — Phase 9G Report (Settings, Tax, Integrations, Staff, Audit & Onboarding)

Last updated: 2026-12-27 | Scope: **Phase 9G.1–9G.4** (`9G.1`–`9G.3` frontend-only; `9G.4` adds minimal read-only `GET /api/v1/merchant/audit-logs` in `platformops` with zero Flyway migrations)

## Verified Backend Contract Matrix

| Route / Checkpoint | Existing Backend Endpoint(s) | Permission & Security Controls | Notes |
|---|---|---|---|
| `/settings` (9G.1) | `GET/PATCH /api/v1/merchant/settings` (`If-Match` required) | `STORE_SETTINGS_MANAGE` (plus `TAX_MANAGE` if touching any tax field); `TENANT_SETTINGS_UPDATED` masks GSTIN | Currency (`INR`), country (`IN`), slug, and tenant lifecycle are platform-managed / read-only |
| `/settings` (9G.1) | `GET/POST /api/v1/merchant/tax-rules`, `GET/PATCH /api/v1/merchant/tax-rules/{taxRuleId}` (`If-Match`) | `TAX_MANAGE`; advisory-locked overlap check (`409`); forward-only immutability on active effective rules; keyset HMAC cursor | Ancillary shipping/COD tax rules are referenced via `rate_rules.shippingTaxRuleId` & `cod_rules.taxRuleId` (`9G.3`) |
| `/payments` (9G.2) | `GET /api/v1/merchant/integrations/payments`, `GET /{id}`, `PUT`, `POST /test?mode=`, `POST /{id}/disable` | `INTEGRATIONS_MANAGE` (`OWNER`-only) + backend step-up MFA + `If-Match` on rotate/disable; unresolved attempts/refunds block `externalAccountId` change & disable | Store COD switch lives on `PATCH /merchant/settings` (`codEnabled`); `REAL_RAZORPAY_TEST_VERIFICATION_PENDING` |
| `/shipping` (9G.3) | `GET/POST/PATCH /api/v1/merchant/shipping-zones` (`If-Match`), `GET/PUT/POST /test/POST /{id}/disable /api/v1/merchant/integrations/shipping` | `INVENTORY_MANAGE` for zones; `INTEGRATIONS_MANAGE` (`OWNER`-only) + backend step-up MFA + `If-Match` for Shiprocket connections | Exposes `shippingTaxRuleId` & `cod_rules.taxRuleId` linkage discovered during 9G.1; `REAL_SHIPROCKET_VERIFICATION_PENDING` |
| `/staff` (9G.4) | `GET /api/v1/merchant/staff`, `PATCH/DELETE /{membershipId}`, `GET/POST /invitations`, `DELETE /invitations/{id}`, `POST /invitations/accept` | `STAFF_ADMIN` (`OWNER`-only) + backend step-up MFA + `If-Match` on role update; verified `MERCHANT` session on accept | Race-safe last-owner protection (`409 LAST_OWNER_CONFLICT`); no staff-seat entitlement enforcement yet (Phase `10E`); no resend endpoint; `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING` |
| `/audit` (9G.4) | `GET /api/v1/merchant/audit-logs` (minimal read-only API added in `platformops`) | `AUDIT_VIEW_FULL` (`OWNER`) or `AUDIT_VIEW_SCOPED` (`MANAGER`, `FINANCE`) | Zero new Flyway migrations (`public.audit_logs` + `FORCE RLS`); shared `KeysetCursorCodec`; strict allowlisted `safe_diff` projection; excludes `platform_audit_logs` |

## Checkpoint Summary Matrix

| Checkpoint | Scope | Commit | Remote CI | Status |
|---|---|---|---|---|
| **9G.1** | `/settings`: store config, GST registration, mod-36 GSTIN check, tax rules CRUD/lifecycle | `874f6a9bad39f3c912639898d71e48fb7de9437a` | `52063994001` | **5/5 passed** (`LIVE_9G1_MERCHANT_SETTINGS_AND_TAX_OK`) |
| **9G.2** | `/payments`: Razorpay TEST/LIVE integration & credential security | `c5da2110ee2468840d372a32c28dd30e9cf57474` (supersedes `cfb5e9e` Gitleaks literal) | `52068145917` | **5/5 passed** (`LIVE_9G2_PAYMENT_INTEGRATIONS_SECURITY_OK`) |
| **9G.3** | `/shipping`: shipping zones/rates, ancillary GST rule selectors & Shiprocket integration | `fce8fba123f92f4e53c15d1d0b48c9569de4680a` | `52072194456` | **5/5 passed** (`LIVE_9G3_SHIPPING_CONFIGURATION_AND_INTEGRATION_OK`) |
| **9G.4** | `/staff`, `/staff/invitations/accept` & `/audit` (read-only tenant audit API + UI) | `eedc2eff76cf233dfb1af4c97a8b8db87256f80c` (supersedes `bafaef2` Gitleaks literal) | `52081796806` | **5/5 passed** (`LIVE_9G4_STAFF_RBAC_AND_AUDIT_OK`) |
| **9G.5** | `/onboarding`: live readiness checklist, `is_test` notification suppression, TEST-only checkout runner | `129b41bf322b241ddcb6838eed736a5e61bd75fd` | `52089462539` | **5/5 passed** (`LIVE_9G5_ONBOARDING_AND_TEST_CHECKOUT_OK`) |
| **9G.6** | Integrated merchant workspace regression, cross-surface TEST isolation, DB verification & Milestone III closure | Pending commit | Pending push | Local verified (`LIVE_9G6_MERCHANT_WORKSPACE_CLOSURE_OK`) |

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

---

## 9G.4 — Staff Management, Invitations, Roles, Permissions & Tenant Audit Viewer

### Minimal Backend Addition (`platformops`, zero Flyway migrations)

- Added strictly read-only tenant-scoped audit API (`GET /api/v1/merchant/audit-logs`) backed by existing `public.audit_logs` (`FORCE RLS`, `idx_audit_logs_tenant_occurred_at`):
  - `MerchantAuditDtos.java`, `MerchantAuditQueryService.java`, `MerchantAuditController.java`, `MerchantAuditSecurityConfigurer.java`
  - Enforces `AUDIT_VIEW_FULL` (`OWNER`) vs. `AUDIT_VIEW_SCOPED` (`MANAGER`, `FINANCE`, excluding `STAFF_*`, `PAYMENT_CONNECTION_*`, `SHIPPING_CONNECTION_*`, `MFA_*`, `TENANT_SETTINGS_*`, `SUPPORT_GRANT_*`, `WORKSPACE_*`, `PLATFORM_USER`, and support-grant rows).
  - Tamper-evident HMAC-SHA256 cursor pagination (`KeysetCursorCodec`), date-window validation, `action`/`actorId`/`resource`/`result` filters, and explicit `safe_diff` key allowlist (never returns raw JSON or `support_grant_id` UUID).
  - Regenerated `packages/api-client/openapi/openapi.json` and TypeScript client (`OpenApiContractSyncTest 1/1`).
  - Added `MerchantAuditIntegrationTests` (`1/1` passed); verified `StaffInvitationIntegrationTests`, `WorkspaceRbacAndLastOwnerIntegrationTests`, `ModularArchitectureTests`, `RbacPermissionMatrixUnitTests` (`112/112` passed), Spotless clean, and `0` Checkstyle violations.

### Frontend Implementation (`apps/merchant-dashboard`)

- **API client exports (`packages/api-client/src/index.ts`):** Re-exported `MerchantAuditEntryView`, `MerchantAuditPageResponse`, `MembershipStatus`, and `InvitationStatus` alongside existing staff/invitation DTOs.
- **Staff feature (`src/features/staff/`):** `staff-api.ts`, `staff-validation.ts`, `InviteStaffDialog.tsx`, `EditStaffRoleDialog.tsx`, `StaffPage.tsx` (chunk `21.34 kB` / `6.33 kB` gzip), and `AcceptInvitationPage.tsx` (chunk `2.53 kB` / `1.23 kB` gzip; mounted at `/staff/invitations/accept` under `RequireMerchantAuth` without `RequireMerchantWorkspace`, strips `?token=` from URL immediately on mount).
- **Audit feature (`src/features/audit/`):** `audit-api.ts`, `AuditLogPage.tsx` (chunk `8.39 kB` / `3.04 kB` gzip; server-side filters, cursor paging, strictly allowlisted `summaryFields` display, `FULL` vs `SCOPED` badge, immutable read-only presentation).
- **Routing (`AppRouter.tsx`):** Lazy-mounted `/staff`, `/staff/invitations/accept`, and `/audit`.

### Acceptance Matrix (`G33`–`G41`, `LIVE_9G4_STAFF_RBAC_AND_AUDIT_OK`)

| ID | Requirement | Verification | Result |
|---|---|---|---|
| G33 | `OWNER` views `/staff`, team members & invitations with masked emails and zero raw tokens | `staff-audit-9g4.test.tsx`, `verify-9g4.mjs` | `PASS` |
| G34 | Create invitation requires fresh step-up MFA; cancelled MFA creates zero rows | `staff-audit-9g4.test.tsx`, `verify-9g4.mjs` | `PASS` |
| G35 | Pending invitation acceptance via `/staff/invitations/accept?token=...` strips URL token & activates membership (note: local email sender redacts tokens; token hash seeded for disposable UI test, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`) | `staff-audit-9g4.test.tsx`, `verify-9g4.mjs`, `StaffInvitationIntegrationTests` | `PASS` |
| G36 | Role edit & `If-Match` `412` conflict reload recovery | `staff-audit-9g4.test.tsx`, `verify-9g4.mjs` | `PASS` |
| G37 | Last-owner revoke/demote blocked (`409 LAST_OWNER_CONFLICT`); non-last revoke immediately yields `403` | `staff-audit-9g4.test.tsx`, `verify-9g4.mjs`, `WorkspaceRbacAndLastOwnerIntegrationTests` | `PASS` |
| G38 | `FULL` audit viewer displays staff lifecycle events with allowlisted summary fields only; zero leaked tokens/emails/`platform_audit_logs` | `MerchantAuditIntegrationTests`, `verify-9g4.mjs` | `PASS` |
| G39 | `SCOPED` audit viewer (`MANAGER`) excludes `STAFF_*`, credential, settings, and `PLATFORM_USER` events | `MerchantAuditIntegrationTests`, `staff-audit-9g4.test.tsx`, `verify-9g4.mjs` | `PASS` |
| G40 | `CATALOG` denied `403` on staff & audit (zero fetches in UI); forged `X-Tenant-Id` `403`; zero cross-tenant audit leak | `MerchantAuditIntegrationTests`, `staff-audit-9g4.test.tsx`, `verify-9g4.mjs` | `PASS` |
| G41 | `5/5` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, `0` storage, `0` console/page errors, persistent PG untouched | `verify-9g4.mjs`, `9g4-*.png` | `PASS` |

### Visual Inspection Notes

- Inspected `docs/evidence/phase-9g/9g4-staff-desktop.png`, `9g4-staff-mobile.png`, `9g4-audit-desktop.png`, and `9g4-audit-mobile.png`: top bars cleanly aligned at `y=0`, `"Cannot revoke last active OWNER"` banner legible, masked emails & effective permission counts accurate, allowlisted audit summary fields rendered cleanly with zero raw JSON or secrets, and mobile tables scroll inside card bounds without page-level overflow.

### Preserved Notes & Open Gates

- Staff seat entitlement enforcement is not implemented yet in `StaffAdministrationService` (`BLOCKED_BY_EXISTING_ENTITLEMENT` / Phase `10E` pending).
- Dedicated invitation resend endpoint does not exist in `MerchantStaffController`; resending requires revoking a pending invite and creating a new one.
- All external open gates remain preserved (`G80 MANUAL_NVDA_PENDING`, `REAL_RAZORPAY_TEST_VERIFICATION_PENDING`, `REAL_SHIPROCKET_VERIFICATION_PENDING`, `REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING`, `MAIN_PROTECTED=False`, `R-02`–`R-05`, `R-07`, CA/GST & DPDP reviews, prod KMS/S3/email infra, field Core Web Vitals, Razorpay iframe a11y, guest lost-response recovery, Phase `10D`/`10E` entitlements, `1 low | 1 moderate` npm advisories).

---

## 9G.5 — Merchant Onboarding Checklist, Isolated TEST Checkout & Readiness Gate

### Backend Additions & Isolation Hardening (zero Flyway migrations)

- **Closed genuine `is_test` notification gap:** Updated `CommerceOrderNotificationContextService.java` and `TransactionalNotificationComposer.java` to suppress customer emails for `is_test = true` orders with reason `"TEST_ORDER"` (verified via `MerchantOnboardingIntegrationTests`, `NotificationDeliveryWorkerIntegrationTest 3/3`, `NotificationPolicyAndRenderingUnitTests 5/5`).
- **Strictly TEST-only payment initiation adapter (`payments`):** Created `TestPaymentInitiationPort.java` and `DefaultTestPaymentInitiationService.java`, unconditionally rejecting `LIVE` connections, executing provider HTTP outside DB transactions, managing lease-fenced `INITIATING -> PENDING/FAILED` `payment_attempts`, and generating schema-compliant 37-char `local_operation_key` (`tchk_<uuid-hex>`, also reused as the Razorpay receipt).
- **Onboarding readiness & isolated TEST checkout API (`platformops`):** Added `MerchantOnboardingDtos.java`, `MerchantOnboardingService.java`, `MerchantOnboardingController.java` (`GET /api/v1/merchant/onboarding/readiness`, `POST /api/v1/merchant/onboarding/test-checkout`), and `MerchantOnboardingSecurityConfigurer.java`. Enforces `OWNER`-only `STORE_SETTINGS_MANAGE`, step-up MFA, `Idempotency-Key` replay, internal HMAC-hashed `guestAccessHash`, `taxablePaise == grandTotalPaise` reconciliation (`taxPaise == 0`), automatic stock reservation release on both success and failure, and `onboarding_states.test_checkout_verified_at` updates only on verified provider order creation.
- **OpenAPI & architecture checks:** Regenerated `packages/api-client/openapi/openapi.json` and TypeScript client (`OpenApiContractSyncTest 1/1`), `ModuleArchitectureTests 2/2`, `MerchantOnboardingIntegrationTests 1/1`, Spotless clean, `0` Checkstyle violations, backend JAR packaged (`184` CycloneDX components).

### Frontend Implementation (`apps/merchant-dashboard`)

- **API client exports (`packages/api-client/src/index.ts`):** Re-exported `MerchantOnboardingReadinessResponse`, `OnboardingChecklistItem`, `EligibleTestVariantView`, `LastTestOrderView`, `RunTestCheckoutRequest`, and `TestCheckoutResultResponse`.
- **Onboarding feature (`src/features/onboarding/`):** `onboarding-api.ts` and `OnboardingPage.tsx` (lazy chunk `12.71 kB` / `4.59 kB` gzip; live `staleTime: 0` + `refetchOnMount: "always"` so returning from `/payments` immediately unlocks the runner, tenant-keyed `<TestCheckoutRunner key={tenantId} />` preventing cross-tenant form leakage, honest Phase `10A` boundary banner, zero fake publish button, `Idempotency-Key` step-up MFA replay).
- **Routing & permissions:** Mounted `/onboarding` in `routes.ts`, `permissions.ts` (`STORE_SETTINGS_MANAGE`, `ownerOnly: true`), `query-keys.ts`, and `AppRouter.tsx`.

### Live Verification Bugs Caught & Remediated

1. **Stale readiness cache:** Returning to `/onboarding` after verifying TEST Razorpay on `/payments` showed cached `canRunTestCheckout: false` until manual refresh -> fixed via `staleTime: 0` and `refetchOnMount: "always"`.
2. **`local_operation_key` length overflow (hidden by `@MockitoBean`):** `"test-chk-" + orderId` (45 chars) violated `payment_attempts.local_operation_key varchar(40)` -> fixed to `"tchk_" + orderId.toString().replace("-", "")` (37 chars), reused as Razorpay receipt, and strengthened `verify-9g5.mjs` to verify explicit `"TEST payment checkout failed"` alert on mock HTTP `502`.

### Acceptance Matrix (`G42`–`G50`, `LIVE_9G5_ONBOARDING_AND_TEST_CHECKOUT_OK`)

| ID | Requirement | Verification | Result |
|---|---|---|---|
| G42 | Live checklist reflects authoritative PG state & refreshes on navigation from `/payments` | `merchant-onboarding-9g5.test.tsx`, `verify-9g5.mjs` | `PASS` |
| G43 | Honest Phase `10A` platform-controlled notice & zero fake merchant publish button (`fakePublishButtonCount: 0`) | `merchant-onboarding-9g5.test.tsx`, `verify-9g5.mjs` | `PASS` |
| G44 | Unserviceable PIN rejected (`422`), leaves `test_checkout_verified_at` null | `MerchantOnboardingIntegrationTests`, `verify-9g5.mjs` | `PASS` |
| G45 | Provider HTTP `502` surfaces failure alert, releases stock hold (`10:0:0:0`), keeps unverified (`provider502StayedUnverified: true`) | `merchant-onboarding-9g5.test.tsx`, `verify-9g5.mjs` | `PASS` |
| G46 | Step-up MFA replay preserves `Idempotency-Key`; duplicate submission replays idempotently | `merchant-onboarding-9g5.test.tsx`, `MerchantOnboardingIntegrationTests` | `PASS` |
| G47 | Isolated TEST order sets `is_test=true`, `payment_attempts.mode='TEST'`, untouched stock `10:0:0:0`, `daily_metrics=0`, `invoices=0`, `test_checkout_verified_at` populated | `verify-9g5.mjs` | `PASS` |
| G48 | `is_test=true` orders suppressed from customer notifications (`testOrder=true`, `eligibleForDelivery=false`, reason `TEST_ORDER`) | `MerchantOnboardingIntegrationTests`, `NotificationDeliveryWorkerIntegrationTest` | `PASS` |
| G49 | `MANAGER` & `CATALOG` denied (`Permission required`, zero fetches, API `403`); forged `X-Tenant-Id` `403`; zero secrets leaked in DOM/audit | `merchant-onboarding-9g5.test.tsx`, `verify-9g5.mjs` | `PASS` |
| G50 | `3/3` 5-tag `axe-core` `0` violations, `8/8` widths `0` overflow, `y=0` screenshots inspected, persistent PG untouched | `verify-9g5.mjs`, `9g5-*.png` | `PASS` |

### Visual Inspection Notes

- Inspected `docs/evidence/phase-9g/9g5-onboarding-desktop.png` and `9g5-onboarding-mobile.png`: top bars cleanly aligned at `y=0`, crisp `9/9` checklist & progress bar, masked `rzp_test_****7D01`, honest Phase `10A` banner with `break-all` gate wrapping at `390px`, clear `MODE: TEST ONLY` & `is_test = true` badges, zero raw secrets, zero clipping or overflow.

---

## 9G.6 — Integrated Merchant Workspace Regression & Milestone III Engineering Closure

- **Integrated Closure Acceptance (`apps/merchant-dashboard/e2e/verify-9g6.mjs` -> `LIVE_9G6_MERCHANT_WORKSPACE_CLOSURE_OK`, `docs/evidence/phase-9g/9g6-verification.json`):**
  - Executed one end-to-end Milestone III journey across disposable PostgreSQL, Redis, headless `worker` JVM, mock Razorpay, and mock Shiprocket: configured settings, TEST Razorpay (step-up MFA), TEST Shiprocket (step-up MFA), ran isolated `TEST` checkout (`KR-MTSJ-M`, `ORD-2026-00001`, `is_test=true`), placed one real HMAC-signed guest storefront COD order (`ORD-2026-00002`), confirmed headless `worker` rolled up **`analytics.summary.eligibleOrderCount === 1`** (strictly excluding `is_test=true`), verified `/orders`, `/staff`, `/audit`, and `/analytics`, confirmed zero raw secrets/emails in `audit_logs`, switched workspace `Kitroom -> Loomcraft` with zero cross-tenant order leakage, verified dedicated Loomcraft-only `OWNER` received **`403`** forging Kitroom `X-Tenant-Id` across all `6/6` routes (`/merchant/settings`, `/merchant/staff`, `/merchant/audit-logs`, `/merchant/onboarding/readiness`, `/merchant/orders`, `/merchant/analytics`), verified `webStorageLength === 0`, and confirmed sign-out redirected to `/auth/login` with subsequent API **`401`**.
  - Verified **`8/8` five-tag `axe-core` states (`0` violations)** (`closure-settings`, `closure-payments`, `closure-shipping`, `closure-onboarding`, `closure-orders`, `closure-staff`, `closure-audit`, `closure-analytics`) and **`8/8` responsive widths (`320..1920`, `0` overflow)**.
  - Visually inspected `docs/evidence/phase-9g/9g6-closure-desktop.png` and `9g6-closure-mobile.png`: crisp `y=0` alignment, masked `rzp_test_****6501`, `9/9` checklist, real `KR-MTSJ-M` runner (`₹3,359.00`), zero clipping or overflow.
  - Persistent Compose PostgreSQL verified completely untouched (`V061`, `61` successful migrations, `0` failed, `80` `FORCE RLS` tables, `tenants=2`, `orders=0`, `products=12`, `merchantUsers=0`, `memberships=0`, `DATABASE_UPGRADE_NOT_APPLICABLE`).
  - External SQL backups preserved in `C:\Projects\commerceos-backups\` (`commerceos-pre-7d6-v055-20261216.sql` `1,001,642` bytes, `commerceos-pre-7e6-v059-20261217.sql` `537,525` bytes).
- **Phase 9G.6 Milestone III Sign-Off:** See [MILESTONE_III_SIGNOFF.md](./MILESTONE_III_SIGNOFF.md). Final local gates passed: **`mvnw clean verify` `692/692` across `130` Surefire suites** (`0` failures, `0` errors, `0` skipped, Spotless `7` format + `902` Java clean, Checkstyle `0`, JAR `102,591,539` bytes, CycloneDX `184` components), **`427/427` Vitest across `96` files**, `typecheck` `6/6`, `build` `6/6`, `prettier` / `peers` / `eslint` / `git diff --check` clean, `audit --audit-level=high` (`0` high/critical; `1 low | 1 moderate`), and `pnpm openapi:check` (`OpenApiContractSyncTest 1/1`, zero drift).
